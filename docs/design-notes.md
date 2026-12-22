# Design notes

Link2Agents was designed by studying two open-source projects that
already solved parts of the same problem. This page records what was
adopted from each, and what was deliberately not adopted. No code was
copied from either project; the patterns were re-implemented against
this project's own constraints (Tailscale as the only transport,
Shizuku as the only privilege, a closed operation list).

## Buddy (Apache-2.0)

[Buddy](https://github.com/ghorbelhamdi/buddy-android)
([F-Droid](https://f-droid.org/packages/app.buddy.assistant/)) runs an
assistant endpoint on the phone itself. Adopted from its on-device
mechanics:

- **Accessibility as the second screen path.** Reading the screen as
  a node tree, dispatching gestures and taking screenshots through an
  accessibility service complements Shizuku, which cannot interact
  with the UI. If one path fails, the other still works. On top of
  the pattern, this project adds a hard rail: the agent never types
  passwords, one-time codes or payment data — password fields render
  masked in the tree and text injection refuses them, checked twice.
- **A shell-privileged helper started by the privilege holder.**
  Buddy serves shell work from a helper process; here the equivalent
  is a deliberately small Shizuku user service that runs the closed
  list of shell templates and nothing else.
- **Self-granting through the held privilege.** Permissions that the
  system allows granting by shell are granted by the app itself
  instead of asking the owner to tap through settings.
- **Survival details.** A boot/update receiver that restarts the
  foreground service *only if it was running before*, and asking for
  the battery-optimization exemption at pairing time.
- **Operations as discrete, typed tools** with a token per
  counterpart, instead of one shared secret for the whole channel.

Not adopted: running the agent on the phone itself, any cloud
component, and any transport other than Tailscale.

## aShell You (GPL-3.0)

[aShell You](https://github.com/DP-Hridayan/aShellYou) is a local
shell over Shizuku. Adopted as a hardening checklist for the Shizuku
binding:

- Warm up the user-service binding when the service starts, not
  lazily on the first order.
- Rebind when the binder dies, invalidate cached state when the
  Shizuku server changes, remember bind failures instead of
  retrying blindly, and clean up death recipients.

Not adopted: the free-form interactive terminal (this project's
executor runs a closed list, by design), uninstalling through
internal APIs instead of `pm`, root support, and ADB toward other
devices.

## The operation catalog as a single source of truth

The closed operation list lives once, in `ops/catalog.json`. The
Android executor, the Python client and the TypeScript SDK in
`ops/ts/` are all generated or checked against it, and the build's
gauntlet fails if any side drifts from the catalog. The TypeScript
SDK is a typed skin over the same protocol: it makes invalid
operations unrepresentable at build time on the agent's side, while
the phone keeps validating everything it receives — the catalog is
a convenience for the agent, never a substitute for the phone's own
rails.
