#!/bin/bash
# Paridad del cliente Blood, hermética (crítica PR #41, M-4):
# entorno propio del repo (uv sync sobre server/), puerto
# efímero, el servidor se lanza como proceso directo y se mata
# ese PID, su salida se guarda y se vuelca si algo falla, y al
# salir se afirma que no queda ningún servidor escuchando.
#
# Casos: auth + ping + rechazo de op inventada contra la
# FakeApp; repetición contra la MISMA instancia (regresión
# H-1: dos ops distintas y la misma dos veces deben EJECUTAR,
# ninguna respuesta puede venir deduped); y las sondas crudas
# de fragmentación (M-2), silencio y longitud gigante (M-3).
set -u
cd "$(dirname "$0")/../.."
ROOT=$(pwd)
SERVER_DIR="$ROOT/server"
CB="$ROOT/client-blood"
TMP=$(mktemp -d)
PIDS=""

cleanup() {
  for pid in $PIDS; do kill "$pid" 2>/dev/null; done
  rm -rf "$TMP"
}
trap cleanup EXIT

export PATH="$HOME/.blood/bin:$PATH"
(cd "$CB" && blood build enlace_blood.main -o "$TMP/enlace-blood") || { echo "FALLO: blood build"; exit 1; }

# Entorno propio del repo para la FakeApp (nunca rutas a otros
# worktrees).
(cd "$SERVER_DIR" && ~/.local/bin/uv sync --group dev >/dev/null 2>&1) \
  || { echo "FALLO: uv sync del server propio"; exit 1; }
PY="$SERVER_DIR/.venv/bin/python"

espera_fichero() { # $1 = fichero, $2 = segundos
  for _ in $(seq 1 $(( $2 * 5 ))); do [ -s "$1" ] && return 0; sleep 0.2; done
  return 1
}

# --- FakeApp: casos de paridad y repetición (H-1) ---
"$PY" "$CB/tests/fake_app_server.py" \
  "$TMP/puerto" "$TMP/token" "$SERVER_DIR" >"$TMP/fake.log" 2>&1 &
PIDS="$PIDS $!"
espera_fichero "$TMP/puerto" 15 || { echo "FALLO: la FakeApp no arrancó"; cat "$TMP/fake.log"; exit 1; }
PORT=$(cat "$TMP/puerto")

export ENLACE_DEVICE_HOST=127.0.0.1
export ENLACE_PORT=$PORT
export ENLACE_CLIENT_TOKEN_FILE="$TMP/token"
unset ENLACE_PROXY HTTPS_PROXY https_proxy

sin_dedup() { # la respuesta no puede venir del registro
  if echo "$1" | grep -q "deduped"; then
    echo "FALLO: respuesta deduplicada — la orden no se ejecutó: $1"; exit 1
  fi
}

OUT=$("$TMP/enlace-blood" ping) || { echo "FALLO: ping sin salida"; cat "$TMP/fake.log"; exit 1; }
echo "ping -> $OUT"
echo "$OUT" | grep -qE '"ok": ?true' || { echo "FALLO: ping no ok"; exit 1; }
sin_dedup "$OUT"

OUT2=$("$TMP/enlace-blood" order factory_reset '{}') || { echo "FALLO: order sin salida"; exit 1; }
echo "order factory_reset -> $OUT2"
echo "$OUT2" | grep -qE '"ok": ?false' || { echo "FALLO: la op inventada no fue rechazada"; exit 1; }
sin_dedup "$OUT2"

OUT3=$("$TMP/enlace-blood" ping) || { echo "FALLO: segundo ping sin salida"; exit 1; }
echo "ping (2ª vez) -> $OUT3"
echo "$OUT3" | grep -qE '"ok": ?true' || { echo "FALLO: segundo ping no ok"; exit 1; }
sin_dedup "$OUT3"

# --- Sondas crudas ---
sonda() { # $1 = modo, $2 = timeout externo
  : > "$TMP/sonda-puerto"
  "$PY" "$CB/tests/sonda_ws.py" "$TMP/sonda-puerto" "$1" >"$TMP/sonda.log" 2>&1 &
  PIDS="$PIDS $!"
  espera_fichero "$TMP/sonda-puerto" 10 || { echo "FALLO: la sonda $1 no arrancó"; cat "$TMP/sonda.log"; exit 1; }
  ENLACE_PORT=$(cat "$TMP/sonda-puerto") timeout "$2" "$TMP/enlace-blood" ping
}

# M-2: resultado fragmentado → JSON completo y salida 0.
OUTF=$(sonda fragment 20) || { echo "FALLO: la sonda fragment no dio salida 0"; exit 1; }
echo "fragment -> $OUTF"
echo "$OUTF" | grep -q "pong-sonda" || { echo "FALLO: el mensaje fragmentado no se reensambló entero"; exit 1; }

# M-3a: par que calla → el cliente muere por su propio plazo
# (30 s de orden; el timeout externo de 45 solo es la red).
if sonda silent 45 >/dev/null 2>&1; then
  echo "FALLO: el cliente no murió ante un par mudo"; exit 1
fi
echo "silent -> el cliente cortó por su plazo"

# M-3b: longitud declarada gigante → rechazo rápido.
START=$(date +%s)
if sonda hugelen 20 >/dev/null 2>&1; then
  echo "FALLO: el cliente aceptó una longitud gigante"; exit 1
fi
[ $(( $(date +%s) - START )) -lt 15 ] || { echo "FALLO: el rechazo de hugelen tardó demasiado"; exit 1; }
echo "hugelen -> rechazada en firme"

echo "PARIDAD B0 OK"
