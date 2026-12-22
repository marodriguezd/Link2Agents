# Link2Agents

Link2Agents lässt einen KI-Agenten auf Ihrem Android-Telefon
arbeiten — Apps installieren und entfernen, sie starten,
Berechtigungen erteilen, eine kleine Menge von Shell-Prüfungen
ausführen und den Bildschirm sehen und berühren — über einen
Kanal, der nur innerhalb Ihres eigenen
[Tailscale](https://tailscale.com)-Netzwerks existiert. Der
Endpunkt lebt auf dem Telefon selbst; Ihr Agent verbindet sich
von dort mit ihm, wo auch immer er läuft.

Es entstand als Ersatz für die übliche WLAN-ADB-Brücke, deren
Fehler strukturell sind: Pairing-Ports, die sich ändern,
Sitzungen, die mitten in einer Installation abreißen, ein
Weiterleitungsprozess, der am Leben bleiben muss. Hier läuft die
Arbeit auf dem Telefon, der Kanal verbindet sich von selbst neu,
und jede Operation des Agenten wird in einen Verlauf geschrieben,
den Sie auf dem Telefon lesen können.

[English README](README.md) · [README en español](README_ES.md) ·
[Français](README_FR.md) · [Italiano](README_IT.md) ·
[简体中文](README_ZH.md)

## Inbetriebnahme

Sie brauchen: ein Android-Telefon (Android 8.0+, API 26) mit
Tailscale, angemeldet in Ihrem Tailnet,
[Shizuku](https://shizuku.rikka.app) darauf laufend, und eine
Maschine für Ihren Agenten, die ebenfalls im Tailnet ist und
Python 3.12+ ausführen kann.

**Ihr Teil sind vier Schritte. Ihr Agent macht alles andere.**

1. Installieren Sie die App auf dem Telefon (bauen Sie sie aus
   diesem Repo, siehe unten, oder nehmen Sie eine daraus gebaute
   APK).
2. Verbinden Sie die App mit Shizuku: Öffnen Sie Link2Agents,
   starten Sie seinen Dienst und erteilen Sie die Shizuku-
   Berechtigung, um die er bittet. Aktivieren Sie auch den
   Bedienungshilfen-Dienst von Link2Agents, wenn der Agent den
   Bildschirm sehen und berühren soll.
3. Erstellen Sie in der App ein *Gegenüber* für Ihren Agenten.
   Die App zeigt ein Token, ein einziges Mal.
4. Geben Sie dieses Token Ihrem Agenten. Fertig.

**Der Teil Ihres Agenten** (dieses Repo ist so geschrieben, dass
ein Agent sich daraus selbst einrichten kann — zeigen Sie ihm
`AGENTS.md`):

```bash
git clone https://github.com/marodriguezd/Link2Agents.git
cd Link2Agents/server
uv sync
./install.sh   # installiert den überwachten Präsenz-Client (systemd)
```

`install.sh` legt ein Zustandsverzeichnis an
(`~/.local/share/enlace-server/`) mit einer Umgebungsdatei (Modus
0600). Darin setzt der Agent `ENLACE_DEVICE_HOST` auf die
Tailscale-Adresse des Telefons — die App zeigt sie auf ihrem
Statusbildschirm — und speichert das Token des Gegenübers in der
Token-Datei, auf die die Umgebungsdatei zeigt. Von da an hält der
Präsenz-Client den Kanal von selbst aufrecht: Er wählt das
Telefon an, beantwortet seine Herzschläge und verbindet sich mit
Backoff neu, wann immer eine der beiden Seiten neu startet.

Das Telefon von der Agentenseite zu steuern ist eine kleine
Python-API (`server/enlace_server/device.py`) und ein typisiertes
TypeScript-SDK (`ops/ts/`):

```python
async with DeviceSession(config, token) as phone:
    await phone.install_apk("app.apk")          # geprüft, dann still installiert
    await phone.order("launch_app", {"package": "com.example.app"})
    tree = await phone.order("screen_tree")     # Passwörter immer maskiert
```

## Die App bauen

Erfordert JDK 21 und das Android SDK (Compile SDK 37).

```bash
./scripts/gauntlet.sh   # das eine Tor: Geheimnis-Scan,
                        # Katalog-Drift-Prüfung, Unit-Tests,
                        # Lint, assembleDebug
```

Die APK landet in `app/build/outputs/apk/debug/`. Die Paket-ID
ist `com.marodriguezd.enlace`; sie bleibt über Versionen stabil,
damit Aktualisierungen darüberinstallieren und das Pairing
erhalten.

## Was der Agent kann

Die Operationsliste ist **geschlossen** — steht eine Operation
nicht in `ops/catalog.json`, führt das Telefon sie nicht aus.
Version 1:

- `ping`, und Präsenz mit Akku, Netzwerk und Warteschlangenstand
  alle 30 s.
- APKs installieren, die über den Kanal selbst hochgeladen
  werden (in Stücken, mit vor jeder Installation geprüfter Größe
  und SHA-256), Pakete deinstallieren, Apps starten.
- Laufzeitberechtigungen erteilen und entziehen.
- Ein benannter Shell-Katalog (`device_info`, `fleet_packages`,
  `battery`, `storage`) — Vorlagen, niemals freier Shell-Text.
- Der Bildschirm, über Bedienungshilfen: Knotenbaum (Inhalte von
  Passwörtern verlassen das Telefon nie), Tippen, Wischen,
  Tasten, Screenshots und Tippen nur in Felder, die keine
  Passwortfelder sind.

Aufträge tragen Client-IDs und werden dedupliziert: Ein Auftrag
erneut zu senden gibt sein aufgezeichnetes Ergebnis zurück,
statt ihn zweimal auszuführen. Aufträge lassen sich bündeln;
ein Bündel wird als Ganzes geprüft, bevor irgendetwas davon
läuft.

## Sicherheitsmodell

- **Ein Token pro Gegenüber, einzeln widerrufbar.** Jeder Agent
  (oder jede Maschine), den Sie koppeln, bekommt ein eigenes
  Token, auf dem Telefon mit Android Keystore verschlüsselt
  gespeichert. Ein Gegenüber in der App zu widerrufen kappt den
  Zugang dieses Agenten sofort und berührt sonst nichts. Es gibt
  kein Master-Token.
- **Der Listener bindet nur an die Tailscale-Adresse des
  Telefons**, zur Laufzeit in 100.64.0.0/10 entdeckt. Er bindet
  nie an 0.0.0.0: keine Oberfläche in Ihrem LAN oder im Internet.
- **Schienen an den gefährlichen Kanten.** Der Agent kann
  Link2Agents selbst nicht deinstallieren, keine Apps außerhalb
  der von Ihnen erlaubten Menge, und es gibt überhaupt keine
  Operation zum Zurücksetzen auf Werkseinstellungen. In
  Passwortfelder zu tippen wird zweimal verweigert, in zwei
  Komponenten.
- **Ein sichtbarer Verlauf.** Jeder angenommene und ausgeführte
  Auftrag wird auf dem Telefon aufgezeichnet, in der App, wo Sie
  ihn lesen können.
- **Ein Not-Aus.** Den Dienst zu stoppen oder die
  Shizuku-Berechtigung zu entziehen stoppt alles auf einmal.
- **Kein Root.** Das Privileg ist Shizuku (ADB-Niveau), nicht
  mehr.

## Aufbau des Repos

- `app/` — die Android-App (Kotlin, Jetpack Compose).
- `server/` — das Python-Backend auf Agentenseite: Präsenz-
  Client, Gerätesitzung, Bündel-Ausführung. Siehe
  `server/README.md`.
- `ops/catalog.json` — die geschlossene Operationsliste, die
  einzige Wahrheitsquelle, gegen die App, Python-Client und
  TypeScript-SDK geprüft werden.
- `ops/ts/` — das TypeScript-SDK.
- `docs/PROTOCOL.md` — das Kanalprotokoll, Frame für Frame
  (auf Spanisch).
- `docs/design-notes.md` — was von Buddy und aShell You
  übernommen wurde, und was nicht.
- `docs/dependencias.md` — das Abhängigkeitsverzeichnis: was
  verwendet wird und die Schwachstellenprüfung hinter jeder
  Wahl (auf Spanisch).
- `AGENTS.md` — der Arbeitsvertrag für einen Agenten, der
  dieses Projekt entwickelt oder einsetzt.

## Lizenz

GPL-3.0. Siehe `LICENSE`.
