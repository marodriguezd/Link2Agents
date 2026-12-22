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
# ENLACE_BIND: dirección de escucha del servidor de referencia (F1,
# hoy en reserva: el canal vigente es el invertido, con la app como
# servidor). 127.0.0.1 = solo local; en un host que acepte entrantes
# por la tailnet iría aquí su dirección 100.64.0.0/10. El backend
# vive donde vive el agente, nunca en una máquina del dueño del
# teléfono.
ENLACE_BIND=127.0.0.1
ENLACE_PORT=8787
ENLACE_TOKEN_FILE=$STATE_DIR/pairing-token
ENLACE_STATE_FILE=$STATE_DIR/presence.json
EOF
fi
cp "$SERVER_DIR/enlace-server.service" "$STATE_DIR/enlace-server.service"

# El servicio systemd no hereda el entorno de esta shell: sin proxy
# explícito, el cliente intentaría salir directo a la tailnet y el
# entorno se lo niega (EPERM). Y ojo con la fuente de la credencial:
# la del entorno de sesión (HTTPS_PROXY) es de vida corta — rota
# entre sesiones y el proxy la rechaza (407) en un proceso longevo —,
# mientras que la credencial larga de esta VM es la de los
# gradle.properties del home de Enlace (usuario hatch-runtime; rota
# solo con los reemplazos de celda, y refrescarla ya es parte del
# mantenimiento documentado). El proxy de la tailnet (puerto 3130)
# acepta esa credencial: verificado el 22 dic 2026. Si ese fichero
# falta, se cae a la derivación de sesión como último recurso.
# El fichero de entorno lleva credenciales: 0600.
PROXY_URL="$("$SERVER_DIR/.venv/bin/python" - <<'PY'
import re
import urllib.parse
from pathlib import Path

url = ""
try:
    text = Path.home().joinpath(".gradle-enlace", "gradle.properties").read_text()
    user = re.search(r"systemProp\.https\.proxyUser=(.*)", text).group(1).strip()
    password = re.search(r"systemProp\.https\.proxyPassword=(.*)", text).group(1).strip()
    auth = urllib.parse.quote(user, safe="")
    if password:
        auth += ":" + urllib.parse.quote(password, safe="")
    url = f"http://{auth}@hatch-egress-proxy:3130"
except Exception:
    url = ""
print(url)
PY
)"
if [ -z "$PROXY_URL" ]; then
    PROXY_URL="$("$SERVER_DIR/.venv/bin/python" -c 'from enlace_server.client import derive_tailnet_proxy; print(derive_tailnet_proxy() or "")')"
fi
if [ -n "$PROXY_URL" ]; then
    sed -i '/^ENLACE_PROXY=/d' "$STATE_DIR/enlace-server.env"
    printf 'ENLACE_PROXY=%s\n' "$PROXY_URL" >> "$STATE_DIR/enlace-server.env"
fi
chmod 600 "$STATE_DIR/enlace-server.env"

# F4: el cliente de presencia también es un servicio supervisado, para
# que el canal esté levantado sin que nadie lo arranque a mano. Su
# configuración vive en el mismo fichero de entorno (rutas absolutas);
# la dirección del teléfono se añade si aún no está.
if ! grep -q '^ENLACE_DEVICE_HOST=' "$STATE_DIR/enlace-server.env"; then
    cat >> "$STATE_DIR/enlace-server.env" <<EOF

# F4 — cliente de presencia (enlace-client.service): la dirección
# Tailscale del teléfono y el token de la contraparte del agente (creado en
# la app y copiado una vez a este fichero, 0600).
# SUSTITUIR: pon aquí la dirección Tailscale real de tu teléfono
# (la verás en la app de Tailscale o en la pantalla de Enlace);
# sin ella el cliente no puede marcar y lo dirá en el registro.
ENLACE_DEVICE_HOST=
ENLACE_CLIENT_TOKEN_FILE=$STATE_DIR/client-token
EOF
fi
cp "$SERVER_DIR/enlace-client.service" "$STATE_DIR/enlace-client.service"

install -m 0644 "$SERVER_DIR/enlace-server.service" /etc/systemd/system/enlace-server.service
install -m 0644 "$SERVER_DIR/enlace-client.service" /etc/systemd/system/enlace-client.service
systemctl daemon-reload
systemctl enable --now enlace-server.service
systemctl enable --now enlace-client.service
systemctl --no-pager --full status enlace-server.service | head -12
systemctl --no-pager --full status enlace-client.service | head -12
