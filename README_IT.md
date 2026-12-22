# Link2Agents

Link2Agents permette a un agente IA di lavorare sul tuo
telefono Android — installare e rimuovere app, avviarle,
concedere permessi, eseguire un piccolo insieme di controlli via
shell, e vedere e toccare lo schermo — attraverso un canale che
esiste solo dentro la tua rete [Tailscale](https://tailscale.com).
L'endpoint vive sul telefono stesso; il tuo agente vi si connette
da dovunque giri.

È nato per sostituire il consueto ponte ADB senza fili, i cui
guasti sono strutturali: porte di abbinamento che cambiano,
sessioni che cadono a metà di un'installazione, un processo di
inoltro che deve restare vivo. Qui il lavoro si esegue sul
telefono, il canale si riconnette da solo e ogni operazione
dell'agente viene scritta in una cronologia che puoi leggere sul
telefono.

[English README](README.md) · [README en español](README_ES.md) ·
[Deutsch](README_DE.md) · [Français](README_FR.md) ·
[简体中文](README_ZH.md)

## Avvio

Ti serve: un telefono Android (Android 8.0+, API 26) con
Tailscale collegato alla tua tailnet,
[Shizuku](https://shizuku.rikka.app) in esecuzione su di esso, e
una macchina per il tuo agente che sia anch'essa nella tailnet e
possa eseguire Python 3.12+.

**La tua parte sono quattro passi. Il tuo agente fa tutto il
resto.**

1. Installa l'app sul telefono (compilala da questo repo, vedi
   sotto, o usa un APK compilato da esso).
2. Collega l'app a Shizuku: apri Link2Agents, avvia il suo
   servizio e concedi il permesso Shizuku che ti chiede. Attiva
   anche il servizio di accessibilità di Link2Agents se vuoi che
   l'agente veda e tocchi lo schermo.
3. Nell'app, crea una *controparte* per il tuo agente. L'app
   mostra un token, una sola volta.
4. Dai quel token al tuo agente. Fatto.

**La parte del tuo agente** (questo repo è scritto perché un
agente possa montarselo da solo a partire da esso: indicagli
`AGENTS.md`):

```bash
git clone https://github.com/marodriguezd/Link2Agents.git
cd Link2Agents/server
uv sync
./install.sh   # installa il client di presenza supervisionato (systemd)
```

`install.sh` crea una directory di stato
(`~/.local/share/enlace-server/`) con un file di ambiente (modo
0600). Dentro, l'agente imposta `ENLACE_DEVICE_HOST` sull'indirizzo
Tailscale del telefono — l'app lo mostra nella sua schermata di
stato — e salva il token della controparte nel file di token che
l'ambiente indica. Da lì il client di presenza mantiene il canale
su da solo: chiama il telefono, risponde ai suoi battiti e si
riconnette con backoff ogni volta che uno dei due lati si
riavvia.

Guidare il telefono dal lato dell'agente è una piccola API
Python (`server/enlace_server/device.py`) e un SDK TypeScript
tipizzato (`ops/ts/`):

```python
async with DeviceSession(config, token) as phone:
    await phone.install_apk("app.apk")          # verificato, poi installato in silenzio
    await phone.order("launch_app", {"package": "com.example.app"})
    tree = await phone.order("screen_tree")     # password sempre mascherate
```

## Compilare l'app

Richiede JDK 21 e l'SDK di Android (compile SDK 37).

```bash
./scripts/gauntlet.sh   # l'unico cancello: scansione segreti,
                        # controllo di deriva del catalogo, test
                        # unitari, lint, assembleDebug
```

L'APK finisce in `app/build/outputs/apk/debug/`. L'id del
pacchetto è `com.marodriguezd.enlace`; resta stabile tra le
versioni perché gli aggiornamenti si installino sopra e
conservino l'abbinamento.

## Cosa può fare l'agente

L'elenco delle operazioni è **chiuso** — se un'operazione non è
in `ops/catalog.json`, il telefono non la esegue. Versione 1:

- `ping`, e presenza con batteria, rete e stato della coda ogni
  30 s.
- Installare APK caricati attraverso il canale stesso (a pezzi,
  con dimensione e SHA-256 verificati prima di installare
  qualsiasi cosa), disinstallare pacchetti, avviare app.
- Concedere e revocare permessi di esecuzione.
- Un catalogo shell con nome (`device_info`, `fleet_packages`,
  `battery`, `storage`) — modelli, mai testo shell libero.
- Lo schermo, via accessibilità: albero dei nodi (il contenuto
  delle password non lascia mai il telefono), tocco, scorrimento,
  tasti, schermate e digitazione solo nei campi che non sono di
  password.

Gli ordini portano id del client e vengono deduplicati:
rinviare un ordine restituisce il suo risultato registrato
invece di eseguirlo due volte. Gli ordini si possono raggruppare
in lotti; un lotto viene validato per intero prima che qualsiasi
cosa venga eseguita.

## Modello di sicurezza

- **Un token per controparte, revocabile da solo.** Ogni agente
  (o macchina) che abbini riceve il suo token, conservato sul
  telefono cifrato con Android Keystore. Revocare una controparte
  nell'app taglia l'accesso di quell'agente all'istante e non
  tocca nient'altro. Non esiste un token maestro.
- **L'ascolto si lega solo all'indirizzo Tailscale del
  telefono**, scoperto a runtime in 100.64.0.0/10. Non si lega
  mai a 0.0.0.0: nessuna superficie sulla tua LAN né su internet.
- **Binari sui bordi pericolosi.** L'agente non può
  disinstallare Link2Agents stesso, non può disinstallare app
  fuori dall'insieme che consenti, e non esiste alcuna
  operazione di ripristino di fabbrica. Digitare nei campi
  password viene rifiutato due volte, in due componenti.
- **Una cronologia visibile.** Ogni ordine accettato ed eseguito
  viene registrato sul telefono, nell'app, dove puoi leggerlo.
- **Un interruttore di arresto.** Fermare il servizio o revocare
  il permesso Shizuku ferma tutto, in una volta.
- **Niente root.** Il privilegio è Shizuku (livello ADB), niente
  di più.

## Struttura del repo

- `app/` — l'app Android (Kotlin, Jetpack Compose).
- `server/` — il backend Python dal lato dell'agente: client di
  presenza, sessione del dispositivo, esecutore di lotti. Vedi
  `server/README.md`.
- `ops/catalog.json` — l'elenco chiuso delle operazioni, l'unica
  fonte di verità contro cui si verificano l'app, il client
  Python e l'SDK TypeScript.
- `ops/ts/` — l'SDK TypeScript.
- `docs/PROTOCOL.md` — il protocollo del canale, frame per
  frame (in spagnolo).
- `docs/design-notes.md` — cosa è stato adottato da Buddy e da
  aShell You, e cosa no.
- `docs/dependencias.md` — il registro delle dipendenze: cosa
  si usa e il controllo di vulnerabilità dietro ogni scelta (in
  spagnolo).
- `AGENTS.md` — il contratto di lavoro per un agente che
  sviluppi o dispieghi questo progetto.

## Licenza

GPL-3.0. Vedi `LICENSE`.
