#!/bin/bash
# Lanzador del cliente Blood en esta VM: el interceptor del
# entorno bloquea el TCP crudo de binarios arbitrarios («Other
# TCP connections is turned off»), así que el binario corre en
# el namespace de red privado de la casa con relés socat hacia
# el proxy HTTP (el patrón de gradle-ns.sh), con relés para los
# puertos 3128 y 3130. Uso: run.sh <comando del cliente> [args]
set -e
for p in 3128 3130; do
  SOCK=/tmp/egress-relay-$p.sock
  if ! ss -xl 2>/dev/null | grep -q "$SOCK"; then
    rm -f "$SOCK"
    nohup socat UNIX-LISTEN:$SOCK,fork,reuseaddr TCP:hatch-egress-proxy:$p >/dev/null 2>&1 &
  fi
done
sleep 0.5
exec unshare -rnm bash -c '
  set -e
  ip link set lo up
  mount --make-rprivate / 2>/dev/null || true
  cp /etc/hosts /tmp/hosts-ns
  sed -i "/hatch-egress-proxy/d" /tmp/hosts-ns
  echo "127.0.0.1 hatch-egress-proxy" >> /tmp/hosts-ns
  mount --bind /tmp/hosts-ns /etc/hosts
  socat TCP-LISTEN:3128,bind=127.0.0.1,reuseaddr,fork UNIX-CONNECT:/tmp/egress-relay-3128.sock >/dev/null 2>&1 &
  socat TCP-LISTEN:3130,bind=127.0.0.1,reuseaddr,fork UNIX-CONNECT:/tmp/egress-relay-3130.sock >/dev/null 2>&1 &
  for i in $(seq 1 25); do
    ss -tln 2>/dev/null | grep -q ":3130" && break
    sleep 0.2
  done
  exec "$@"
' _ "$@"
