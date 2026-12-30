#!/bin/bash
# Paridad B0 del cliente Blood: contra la FakeApp de la suite
# Python (el mismo doble que juzga al cliente Python) comprueba
# auth, la orden ping con su resultado y el rechazo de una op
# fuera del catálogo cerrado.
set -u
cd "$(dirname "$0")/.."
ROOT=$(cd .. && pwd)
SERVER_DIR="$ROOT/server"
PORT=18787
TMP=$(mktemp -d)
TOKEN_FILE="$TMP/token"

export PATH="$HOME/.blood/bin:$PATH"
blood build enlace_blood.main -o "$TMP/enlace-blood" || exit 1

(cd "$SERVER_DIR" && ~/workspace/Enlace-fgs/server/.venv/bin/python \
  "$ROOT/client-blood/tests/fake_app_server.py" $PORT "$TOKEN_FILE" "$SERVER_DIR" \
  >/dev/null 2>&1) &
SERVER_PID=$!
trap 'kill $SERVER_PID 2>/dev/null; rm -rf "$TMP"' EXIT
for _ in $(seq 1 50); do [ -f "$TOKEN_FILE" ] && break; sleep 0.2; done

export ENLACE_DEVICE_HOST=127.0.0.1
export ENLACE_PORT=$PORT
export ENLACE_CLIENT_TOKEN_FILE="$TOKEN_FILE"
unset ENLACE_PROXY

OUT=$("$TMP/enlace-blood" ping) || { echo "FALLO: ping sin salida"; exit 1; }
echo "ping -> $OUT"
echo "$OUT" | grep -qE '"ok": ?true' || { echo "FALLO: ping no ok"; exit 1; }
echo "$OUT" | grep -q "pong" || { echo "FALLO: ping sin pong"; exit 1; }

OUT2=$("$TMP/enlace-blood" order factory_reset '{}') || { echo "FALLO: order sin salida"; exit 1; }
echo "order factory_reset -> $OUT2"
echo "$OUT2" | grep -qE '"ok": ?false' || { echo "FALLO: la op inventada no fue rechazada"; exit 1; }

echo "PARIDAD B0 OK"
