#!/usr/bin/env bash
# Enlace gauntlet: the one verification command, identical locally and in CI.
# Order: secret guardrail -> unit tests -> lint (warnings are errors) -> assemble.
set -euo pipefail
cd "$(dirname "$0")/.."

GRADLE_CMD="${GRADLE_CMD:-./gradlew}"

echo "== guardrail: no secrets or private keys in sources =="
if grep -RInE 'BEGIN (RSA |EC |OPENSSH )?PRIVATE KEY|api[_-]?key[[:space:]]*=[[:space:]]*"[^"]+"' app/src/main/java; then
  echo "GUARDRAIL FAILED: possible secret in sources" >&2
  exit 1
fi

echo "== catalog drift check =="
python3 scripts/check-catalog.py

echo "== unit tests =="
$GRADLE_CMD :app:testDebugUnitTest

echo "== lint =="
$GRADLE_CMD :app:lintDebug

echo "== assemble =="
$GRADLE_CMD :app:assembleDebug

echo "GAUNTLET GREEN"
