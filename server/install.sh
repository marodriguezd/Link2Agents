#!/usr/bin/env bash
# Instala (o reinstala) el servicio systemd de Enlace en esta máquina.
# Idempotente. El código, el token y el estado viven bajo $HOME y
# sobreviven a los reemplazos de VM; la unidad en /etc/systemd/system
# no, así que tras un reemplazo basta volver a ejecutar este script.
set -euo pipefail

SERVER_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
STATE_DIR="$HOME/.local/share/enlace-server"
UV="${UV:-$HOME/.local/bin/uv}"

cd "$SERVER_DIR"
"$UV" sync --no-dev

mkdir -p "$STATE_DIR"
if [ ! -f "$STATE_DIR/enlace-server.env" ]; then
    # Ojo: el servicio systemd no hereda el HOME de esta shell (corre
    # como root, cuyo home es /root), así que las rutas del token y del
    # estado se fijan aquí en absoluto; si no, cada contexto crearía
    # los suyos en un sitio distinto.
    cat > "$STATE_DIR/enlace-server.env" <<EOF
# Configuración del servidor de Enlace (ver server/README.md).
# ENLACE_BIND: dirección de escucha. 127.0.0.1 = solo local: el
# despliegue en la tailnet está aparcado porque el cliente Tailscale
# de esta VM no acepta entrantes (decisión y detalle en el README).
# Si la plataforma lo permite, aquí irá 100.64.0.20 (la dirección
# tailnet de la VM; el backend es siempre el de Astel, nunca una
# máquina de Miguel).
ENLACE_BIND=127.0.0.1
ENLACE_PORT=8787
ENLACE_TOKEN_FILE=$STATE_DIR/pairing-token
ENLACE_STATE_FILE=$STATE_DIR/presence.json
EOF
fi
cp "$SERVER_DIR/enlace-server.service" "$STATE_DIR/enlace-server.service"

install -m 0644 "$SERVER_DIR/enlace-server.service" /etc/systemd/system/enlace-server.service
systemctl daemon-reload
systemctl enable --now enlace-server.service
systemctl --no-pager --full status enlace-server.service | head -12
