#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -XX:ActiveProcessorCount=${LOCAL_JAVA_PROCESSORS:-4}"
tests='PolicyReplayTest,ReleaseSignalsTest,PolicyEvaluatorTest,EvidenceAdapterTest,ReleaseLedgerIT'
if [[ -n "${BENCH_TARGETS:-}" ]]; then tests=ControlBenchIT; fi
if [[ -n "${CONTROL_DB_URL:-}" ]]; then
  mvn -B -pl control-plane -Dtest="$tests" test "$@"
  exit
fi
for tool in initdb pg_ctl createdb; do command -v "$tool" >/dev/null; done
tmp="$(mktemp -d "${TMPDIR:-/tmp}/release-control.XXXXXXXX")"
trap 'pg_ctl -D "$tmp/db" -m immediate stop >/dev/null 2>&1 || true; rm -rf "$tmp"' EXIT
port="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])')"
initdb -D "$tmp/db" -U release --auth=trust >/dev/null
pg_ctl -D "$tmp/db" -l "$tmp/postgres.log" -o "-p $port -h 127.0.0.1 -k /tmp -c log_statement=none" -w start >/dev/null
createdb -h 127.0.0.1 -p "$port" -U release release_control
CONTROL_DB_URL="jdbc:postgresql://127.0.0.1:$port/release_control" CONTROL_DB_USER=release \
  mvn -B -pl control-plane -Dtest="$tests" test "$@"
