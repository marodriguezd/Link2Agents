#!/usr/bin/env bash
# Guardián de las unidades systemd de Enlace (deuda de F4).
#
# Un reemplazo de celda de la VM se lleva el registro de las
# unidades aunque los ficheros sigan en /etc/systemd/system (pasó
# el 22 dic 2026 a las 12:13: el canal estuvo caído 20 minutos
# hasta que alguien re-corrió install.sh a mano). Este script lo
# detecta y lo repara solo: si falta alguna unidad o el cliente
# no está activo, reinstala con install.sh (idempotente).
#
# Salida: silencio si todo está bien; una línea RESTAURADO si ha
# tenido que actuar. Pensado para correr periódicamente (cron).
set -uo pipefail

SERVER_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

units_ok() {
    systemctl cat enlace-client.service >/dev/null 2>&1 || return 1
    systemctl cat enlace-server.service >/dev/null 2>&1 || return 1
    systemctl is-active --quiet enlace-client.service || return 1
    systemctl is-active --quiet enlace-server.service || return 1
    return 0
}

if units_ok; then
    exit 0
fi

"$SERVER_DIR/install.sh" >/dev/null 2>&1

if units_ok; then
    echo "RESTAURADO: las unidades de Enlace faltaban o estaban caídas; install.sh las ha repuesto."
    exit 0
fi

echo "ERROR: ni tras install.sh quedan activas las unidades de Enlace."
exit 1
