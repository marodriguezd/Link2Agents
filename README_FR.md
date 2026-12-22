# Link2Agents

Link2Agents permet à un agent IA de travailler sur votre
téléphone Android — installer et retirer des applications, les
lancer, accorder des autorisations, exécuter un petit ensemble
de vérifications par shell, et voir et toucher l'écran — par un
canal qui n'existe qu'à l'intérieur de votre propre réseau
[Tailscale](https://tailscale.com). Le point d'accès vit sur le
téléphone lui-même ; votre agent s'y connecte depuis l'endroit
où il tourne.

Il a été construit pour remplacer le pont ADB sans fil habituel,
dont les échecs sont structurels : ports d'appairage qui
changent, sessions qui tombent au milieu d'une installation,
processus de transfert qui doit rester en vie. Ici, le travail
s'exécute sur le téléphone, le canal se reconnecte tout seul, et
chaque opération de l'agent est inscrite dans un historique que
vous pouvez lire sur le téléphone.

[English README](README.md) · [README en español](README_ES.md) ·
[Deutsch](README_DE.md) · [Italiano](README_IT.md) ·
[简体中文](README_ZH.md)

## Mise en route

Il vous faut : un téléphone Android (Android 8.0+, API 26) avec
Tailscale connecté à votre tailnet,
[Shizuku](https://shizuku.rikka.app) en marche dessus, et une
machine pour votre agent, elle aussi dans le tailnet, capable
d'exécuter Python 3.12+.

**Votre part tient en quatre étapes. Votre agent fait tout le
reste.**

1. Installez l'application sur le téléphone (compilez-la depuis
   ce dépôt, voir plus bas, ou prenez un APK compilé à partir de
   lui).
2. Connectez l'application à Shizuku : ouvrez Link2Agents,
   démarrez son service et accordez l'autorisation Shizuku
   qu'elle demande. Activez aussi le service d'accessibilité de
   Link2Agents si vous voulez que l'agent voie et touche
   l'écran.
3. Dans l'application, créez un *interlocuteur* pour votre
   agent. L'application affiche un jeton, une seule fois.
4. Donnez ce jeton à votre agent. Terminé.

**La part de votre agent** (ce dépôt est écrit pour qu'un agent
puisse s'y installer tout seul — montrez-lui `AGENTS.md`) :

```bash
git clone https://github.com/marodriguezd/Link2Agents.git
cd Link2Agents/server
uv sync
./install.sh   # installe le client de présence supervisé (systemd)
```

`install.sh` crée un répertoire d'état
(`~/.local/share/enlace-server/`) avec un fichier d'environnement
(mode 0600). Dedans, l'agent met `ENLACE_DEVICE_HOST` à l'adresse
Tailscale du téléphone — l'application l'affiche sur son écran
d'état — et enregistre le jeton de l'interlocuteur dans le
fichier de jeton que l'environnement indique. À partir de là, le
client de présence maintient le canal tout seul : il appelle le
téléphone, répond à ses battements et se reconnecte avec un
backoff chaque fois qu'un des deux côtés redémarre.

Piloter le téléphone côté agent, c'est une petite API Python
(`server/enlace_server/device.py`) et un SDK TypeScript typé
(`ops/ts/`) :

```python
async with DeviceSession(config, token) as phone:
    await phone.install_apk("app.apk")          # vérifié, puis installé en silence
    await phone.order("launch_app", {"package": "com.example.app"})
    tree = await phone.order("screen_tree")     # mots de passe toujours masqués
```

## Compiler l'application

Requiert JDK 21 et le SDK Android (compile SDK 37).

```bash
./scripts/gauntlet.sh   # la seule porte : balayage de secrets,
                        # contrôle de dérive du catalogue, tests
                        # unitaires, lint, assembleDebug
```

L'APK arrive dans `app/build/outputs/apk/debug/`. L'identifiant
de paquet est `com.marodriguezd.enlace` ; il reste stable d'une
version à l'autre pour que les mises à jour s'installent par-dessus
et conservent l'appairage.

## Ce que l'agent peut faire

La liste des opérations est **fermée** — si une opération n'est
pas dans `ops/catalog.json`, le téléphone ne l'exécute pas.
Version 1 :

- `ping`, et une présence avec batterie, réseau et état de la
  file toutes les 30 s.
- Installer des APK envoyés par le canal lui-même (par morceaux,
  avec taille et SHA-256 vérifiés avant toute installation),
  désinstaller des paquets, lancer des applications.
- Accorder et révoquer des autorisations d'exécution.
- Un catalogue shell nommé (`device_info`, `fleet_packages`,
  `battery`, `storage`) — des modèles, jamais de texte shell
  libre.
- L'écran, par l'accessibilité : arbre de nœuds (le contenu des
  mots de passe ne quitte jamais le téléphone), toucher, glisser,
  touches, captures d'écran, et saisie uniquement dans les champs
  qui ne sont pas des champs de mot de passe.

Les ordres portent des identifiants client et sont dédupliqués :
renvoyer un ordre rend son résultat enregistré au lieu de
l'exécuter deux fois. Les ordres peuvent se regrouper en lots ;
un lot est validé en entier avant que quoi que ce soit ne
s'exécute.

## Modèle de sécurité

- **Un jeton par interlocuteur, révocable séparément.** Chaque
  agent (ou machine) que vous appairez reçoit son propre jeton,
  stocké sur le téléphone chiffré avec Android Keystore. Révoquer
  un interlocuteur dans l'application coupe l'accès de cet agent
  immédiatement et ne touche à rien d'autre. Il n'y a pas de
  jeton maître.
- **L'écoute ne se lie qu'à l'adresse Tailscale du téléphone**,
  découverte à l'exécution dans 100.64.0.0/10. Elle ne se lie
  jamais à 0.0.0.0 : aucune surface sur votre LAN ni sur
  internet.
- **Des garde-fous sur les bords dangereux.** L'agent ne peut
  pas désinstaller Link2Agents lui-même, ne peut pas désinstaller
  d'applications hors de l'ensemble que vous autorisez, et il
  n'existe aucune opération de réinitialisation d'usine. Saisir
  dans les champs de mot de passe est refusé deux fois, dans deux
  composants.
- **Un historique visible.** Chaque ordre accepté et exécuté est
  enregistré sur le téléphone, dans l'application, où vous
  pouvez le lire.
- **Un bouton d'arrêt.** Arrêter le service ou révoquer
  l'autorisation Shizuku arrête tout, d'un coup.
- **Pas de root.** Le privilège est Shizuku (niveau ADB), rien de
  plus.

## Structure du dépôt

- `app/` — l'application Android (Kotlin, Jetpack Compose).
- `server/` — le backend Python côté agent : client de présence,
  session d'appareil, exécuteur de lots. Voir `server/README.md`.
- `ops/catalog.json` — la liste fermée des opérations, la source
  unique de vérité contre laquelle l'application, le client
  Python et le SDK TypeScript sont vérifiés.
- `ops/ts/` — le SDK TypeScript.
- `docs/PROTOCOL.md` — le protocole du canal, trame par trame
  (en espagnol).
- `docs/design-notes.md` — ce qui a été adopté de Buddy et
  d'aShell You, et ce qui ne l'a pas été.
- `docs/dependencias.md` — le registre des dépendances : ce qui
  est utilisé et le contrôle de vulnérabilités derrière chaque
  choix (en espagnol).
- `AGENTS.md` — le contrat de travail pour un agent qui
  développe ou déploie ce projet.

## Licence

GPL-3.0. Voir `LICENSE`.
