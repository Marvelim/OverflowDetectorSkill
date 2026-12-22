#!/usr/bin/env bash
set -euo pipefail

SKILL_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_FILE="$SKILL_DIR/.runtime/env.sh"

OVERFLOW_DETECTOR_MODE="${OVERFLOW_DETECTOR_MODE:-local}"
JAVA_BIN="${JAVA_BIN:-}"
Z3_PATH="${Z3_PATH:-}"

if [[ -f "$ENV_FILE" ]]; then
  # shellcheck source=/dev/null
  source "$ENV_FILE"
fi

if [[ "$OVERFLOW_DETECTOR_MODE" == "docker" ]]; then
  exec docker run --rm -v "$(pwd):/work" -w /work overflow-detector "$@"
fi

JAR_PATH="$SKILL_DIR/engine/build/OverflowDetector.jar"
if [[ ! -f "$JAR_PATH" ]]; then
  echo "[OverflowDetector] Missing $JAR_PATH. Run isolated build first (see INSTALL.md)." >&2
  exit 1
fi

if [[ -z "$JAVA_BIN" ]]; then
  JAVA_BIN="$(command -v java)"
fi

if [[ -n "$Z3_PATH" ]]; then
  export Z3_PATH
fi

exec "$JAVA_BIN" -jar "$JAR_PATH" "$@"
