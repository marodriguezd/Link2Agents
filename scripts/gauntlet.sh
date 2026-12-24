#!/usr/bin/env bash
# Enlace gauntlet: the one verification command, identical locally and in CI.
# Order: secret guardrail -> unit tests -> lint (warnings are errors) -> assemble.
#
# Visibility (fleet logging deployment, 24 Dec 2026): every phase
# emits timestamped start/end lines and everything is mirrored to
# gauntlet.log in the worktree, which CI uploads as an artifact
# always (also on failure). Same checks, same order, same verdict
# — only visibility. The phase runner preserves each phase's exit
# code exactly: a failing phase stops the run with its own code.
set -euo pipefail
cd "$(dirname "$0")/.."

GRADLE_CMD="${GRADLE_CMD:-./gradlew}"
LOG_FILE="${GAUNTLET_LOG:-$PWD/gauntlet.log}"

stamp() { date '+%Y-%m-%d %H:%M:%S %z'; }

# Runs one phase: timestamped header/footer in console and log,
# the phase's own output teed to both, and the phase's exit code
# propagated (PIPESTATUS[0], never tee's).
run_phase() {
  local name="$1"; shift
  echo "== [$name] inicio $(stamp) ==" | tee -a "$LOG_FILE"
  local start=$SECONDS
  local rc=0
  "$@" 2>&1 | tee -a "$LOG_FILE" || rc=${PIPESTATUS[0]}
  echo "== [$name] fin $(stamp) (rc=$rc, $((SECONDS - start))s) ==" | tee -a "$LOG_FILE"
  if [ "$rc" -ne 0 ]; then
    exit "$rc"
  fi
}

guardrail() {
  if grep -RInE 'BEGIN (RSA |EC |OPENSSH )?PRIVATE KEY|api[_-]?key[[:space:]]*=[[:space:]]*"[^"]+"' app/src/main/java; then
    echo "GUARDRAIL FAILED: possible secret in sources" >&2
    return 1
  fi
}

: > "$LOG_FILE"
echo "== gauntlet inicio $(stamp) (head: $(git rev-parse --short HEAD 2>/dev/null || echo 'sin git')) ==" | tee -a "$LOG_FILE"

run_phase "guardrail: no secrets or private keys in sources" guardrail
run_phase "catalog drift check" python3 scripts/check-catalog.py
run_phase "unit tests" $GRADLE_CMD :app:testDebugUnitTest
run_phase "lint" $GRADLE_CMD :app:lintDebug
run_phase "assemble" $GRADLE_CMD :app:assembleDebug

echo "GAUNTLET GREEN ($(stamp))" | tee -a "$LOG_FILE"
