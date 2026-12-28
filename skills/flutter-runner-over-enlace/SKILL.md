---
name: flutter-runner-over-enlace
description: Run Flutter integration tests (the flutter test runner leg) with the Android device reached through Enlace instead of ADB — the shadow-SDK adb adapter pattern, the debug trampoline that starts the Dart VM service, the measured channel throughput, and the one authorized exception (bulk APK transfer may ride ADB as a dumb pipe). Use when wiring a Flutter project's test harness to an Enlace channel, or when a VM service tunnel open is rejected.
---

# Flutter runner over Enlace

How a Flutter test harness reaches the device through Enlace
(Link2Agents) instead of ADB: what the channel carries, what it
costs, and the two patterns that make the stock Flutter tooling
work against it. Everything marked *proven* was measured on a
real device (Nothing Phone 3a) on 22 Dec 2026; the wire details
live in `docs/PROTOCOL.md` («Puentes de flujo»), which wins over
this summary.

## What goes through Enlace

Discovery, launch, permission grants, the screen, the visible
history — and the **VM service tunnel** (`vm_service_tunnel`,
`DeviceSession.open_vm_tunnel(package)`), which replaces
`adb forward` for the Dart VM service channel: the client opens
a local TCP listener and the runner talks to it as if a forward
existed. One bridge per session, windowed flow, opens and closes
recorded on the phone. *Proven*: a `getVM` RPC crossed the
bridge whole and answered with its `"type":"VM"` JSON.

## The measured cost: plan transfers around it

The channel's effective upload throughput is **1.49 MB/s**,
measured **23 Dec 2026** (the F3 route: binary WebSocket
frames, 1 MiB chunks, an 8 MiB sliding window with cumulative
acks; Wi-Fi, a 20 MiB file, measured paired against the old
route — 492 s down to 14.1 s, ×35). At that rate a 329 MB APK
crosses in ~4 minutes and a 486 MB model in ~5–6 minutes; the
remaining ceiling is the path (egress proxy + tailnet/DERP),
not the protocol, and a dedicated loop is pushing the channel
toward that path's theoretical maximum. **History**: the
pre-F3 route (base64, ack-per-chunk stop-and-wait) measured
~42–56 KB/s — an 86 MB debug APK took ~25–30 minutes — and was
retired by F3 on 23 Dec 2026; citing ~56 KB/s as the current
figure is drift. Throughput figures here are dated on purpose:
re-measure before planning a transfer around them. The upload size
cap decided where bulk bytes could travel until 28 Dec 2026
(200 MB — a payload above it was refused at any speed); the
large-payloads loop lifted it to 2 GiB that day, with the
SHA-256 verified in streaming, so the cap no longer decides:

- **Authorized exception (the device owner's call, 22 Dec
  2026, 20:30):** ADB may be used **only to transfer/install
  the APK file** when a measured channel upload would take
  hours — the case in point is a 329 MB test APK (~100 min at
  the measured rate). Bytes only, as a **dumb pipe**: launch,
  the tunnel, logcat and the test session remain Enlace-only,
  and **if the channel upload measures viable, the exception is
  not used**. If a step decides or verifies something, it is an
  Enlace operation, never an ADB one. And the exception is a
  **bridge loan, not a destination**: the product's north star
  is that an agent needs nothing beyond Enlace to work on the
  phone, so this exception dies the day the channel covers the
  transfer at a viable speed (see the throughput improvement
  below).
  *Dated note (26 Dec 2026): at the F3 rate measured on 23 Dec
  2026, the 329 MB case above crosses in ~4 minutes, so the
  time condition alone no longer triggers the exception for
  APK-sized payloads; its live trigger today is the 200 MB
  upload cap, which refuses larger payloads at any speed. The
  large-payloads loop removes the cap and keeps pushing the
  rate — each step retires one of the exception's reasons to
  exist.*
  *Dated note (28 Dec 2026): the cap is lifted — uploads now
  accept up to 2 GiB with the SHA-256 fed in streaming and a
  streaming sender, so the exception's only remaining trigger
  is its original one: a transfer whose MEASURED time would
  run to hours. The loop's remaining work (generic verified
  delivery to a destination, path tuning) keeps retiring the
  exception's reasons to exist.*
- Small APKs and every other operation stay on the channel;
  uploads there are idempotent (a lost chunk ack is resent, the
  phone re-acks without rewriting, the final SHA-256 rules).

**Open improvement — a cheaper wireless-debugging port rescue**
(registered 22 Dec 2026). Using the exception means finding the
phone's wireless-debugging port, which rotates. Today that is
rescued by driving Settings with accessibility — search
«depuración inalámbrica», enter, read the IP and port — which
works but costs more gestures than it should. Wanted: the
shortest verified route to that screen (a direct settings
intent, a search shortcut, the quick-settings tile), or no
screen at all (reading adbd's listener from the shell side
through Enlace itself). Until one verifies, the navigation
route stands; the operator's house copy of this skill carries
the candidate list in full.

## Pattern 1: the debug trampoline (proven)

A Flutter app launched bare — launcher icon or a plain
`launch_app` — does **not** start its Dart VM service. The
service is switched on by the debugging launch context: the
intent extras the Flutter tool sends with `am start`, read by
the embedding's `FlutterShellArgs`. A test app that must be
reachable by the runner therefore carries its own debug launch:

- A tiny trampoline activity is the LAUNCHER activity; it
  relaunches the real `FlutterActivity` with the extras and
  finishes.
- Extras that matter: **`vm-service-port`** as an **int** extra
  (a fixed, known port — discovery and the runner both stop
  guessing) and **`disable-service-auth-codes`** as a boolean
  extra (the service then serves a **tokenless** URI:
  `ws://127.0.0.1:<port>/ws`, and `/getVM` answers in the
  clear). `enable-checked-mode` and `verify-entry-points`
  (booleans) complete the tool's usual set.
- With auth codes left on, the service only serves under its
  token path and redirects `/` there; the token lives only in
  the service's own logcat announcement. Prefer tokenless in
  test builds.

## Pattern 2: the shadow-SDK adb adapter (first consumer building)

The Flutter tool does not speak Enlace; it looks for `adb`
inside the Android SDK (`$ANDROID_HOME/platform-tools/adb`) and
drives the device with it. The adapter pattern leaves the tool
untouched:

- Build a **shadow SDK**: a directory that mirrors the real SDK
  (symlinks) except `platform-tools/adb`, which is a shim.
- The shim translates the tool's adb vocabulary into Enlace:
  device listing from the channel's presence, installs through
  the catalog (or the dumb-pipe exception above), `am` shell
  calls to the named operations, and `adb forward` to
  `open_vm_tunnel`'s local listener.
- Run the tool with `ANDROID_HOME` pointed at the shadow SDK.

Status: this pattern is being implemented by its first consumer
(a production Flutter harness migrating its runner leg off ADB);
this skill will absorb its measured results as they land. The
tunnel and trampoline it stands on are already proven.

## How this skill improves (SkillOpt)

Every entry in this skill was bought by a **verified failure**
on a real device: something was done wrong or the hard way, the
failure was measured, and the version that does not fail
replaced it. That is the only way material enters — what merely
works is not recorded, except where it can fail, and
unverified reports wait outside until they land verified. If
you run this leg and something fails or costs more than it
should, that failure is the next entry: verify it, distill the
version that does not fail, and update this file (the copies
follow).

## This skill is the canonical source

This file is the source of truth for the runner-leg material.
The channel operator's house skill set carries a working copy
(`enlace-device-channel`) that the fleet's chats use in their
device passes, and project skill sets may vendor a copy too —
**copies follow this file**: when they diverge, this one wins
and the copies are re-synced from it.

## Discovery, briefly

On-device discovery of the VM service endpoint has three routes
(shell identity cannot attribute other apps' sockets in `ss`,
and the logcat announcement is ephemeral): attributed `ss`
listeners → the process's own logcat announcement → a sweep of
unattributed loopback listeners demanding VM identity (the
`getVM` answer names itself; the probe follows the auth-code
redirect). All behind the same gates: fleet package, process
alive, Shizuku ready. A rejected open explains itself in its
`detail` — read it before theorizing; the failure modes and
their readings are in the house notes of the channel's
operators and in `docs/PROTOCOL.md`.
