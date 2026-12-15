#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
state="${COMPOSE_STATE:-.local}"
umask 077
mkdir -p "$state"
if [[ ! -s "$state/runtime.env" ]]; then
  for key in DB_PASSWORD PROBE_TOKEN REPAIR_TOKEN RELEASE_TOKEN GATE_TOKEN OPERATOR_TOKEN; do
    printf '%s=%s\n' "$key" "$(openssl rand -hex 24)"
  done > "$state/runtime.env"
fi
exec docker compose --env-file "$state/runtime.env" "$@"
