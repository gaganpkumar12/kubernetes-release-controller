#!/usr/bin/env bash
# Run the normal healthy rollout against one disposable K3s node on Docker Desktop.
export KIND_NAME="${KIND_NAME:-release-controller-compact}"
export KIND_COMPACT=true
source "$(dirname "$0")/kind-common.sh"
cd "$ROOT"
umask 077
[[ "$KIND_NAME" =~ ^release-controller-compact[a-z0-9-]*$ ]] || { echo "Use a separate release-controller-compact* name" >&2; exit 2; }
case "${1:-run}" in
  down) exec scripts/compact-node.sh down ;;
  up|pilot|good|run) ;;
  *) echo "Usage: $0 [up|pilot|good|run|down]" >&2; exit 2 ;;
esac
require_tools
for tool in javac mvn; do
  command -v "$tool" >/dev/null || { echo "$tool is required" >&2; exit 2; }
done
if [[ ! -f "$KIND_STATE/baseline-ready" ]]; then
  scripts/compact-images.sh
  scripts/kind-up.sh
fi
[[ "${1:-run}" != up ]] || exit 0
# Compile before a release to avoid compiler pressure at transitions.
export KIND_DRIVER_CLASSES="$KIND_STATE/driver"
mkdir -p "$KIND_DRIVER_CLASSES"
javac --release 21 -J-XX:ActiveProcessorCount=2 -J-XX:TieredStopAtLevel=1 -d "$KIND_DRIVER_CLASSES" bench/OpenLoop.java
# Use the Traefik ClusterIP from inside the lab network. Avoid looping back via macOS for each POST.
ip="$(kube -n traefik get service traefik -o jsonpath='{.spec.clusterIP}')"
[[ "$ip" =~ ^[0-9]+(\.[0-9]+){3}$ ]]
export KIND_COMPACT_ROUTER="http://$ip"
export KIND_MAX_INFLIGHT="${KIND_MAX_INFLIGHT:-22}"
export KIND_MIN_DISPATCH_PCT="${KIND_MIN_DISPATCH_PCT:-22}"
export KIND_REQUESTS_PER_SECOND="${KIND_REQUESTS_PER_SECOND:-395}"
export KIND_STAGE_25_REQUESTS_PER_SECOND="${KIND_STAGE_25_REQUESTS_PER_SECOND:-340}"
export KIND_STAGE_100_REQUESTS_PER_SECOND="${KIND_STAGE_100_REQUESTS_PER_SECOND:-85}"
if [[ "${1:-run}" != good ]]; then
  pilot="$(mktemp -d "$KIND_STATE/pilot.XXXXXXXX")"
  echo "Stable-only warm-up and throughput check in $pilot"
  db_stats() {
    cell --request-timeout=15s exec postgres-0 -- psql -XAtq -U release_demo -d release_orders \
      -v ON_ERROR_STOP=1 -c "SELECT json_build_object('at', clock_timestamp(), 'fsync', current_setting('fsync'),
        'synchronous_commit', current_setting('synchronous_commit'), 'writes', sum(writes),
        'write_ms', sum(write_time), 'syncs', sum(fsyncs), 'sync_ms', sum(fsync_time))
        FROM pg_stat_io WHERE object='wal' AND backend_type='client backend'"
  }
  for rate in 50 "$KIND_REQUESTS_PER_SECOND"; do
    duration=12
    if [[ "$rate" == "$KIND_REQUESTS_PER_SECOND" ]]; then
      duration=35
      db_stats > "$pilot/before.json"
    fi
    bench/load.sh --target "cell-01=$KIND_COMPACT_ROUTER" --rate "$rate" --seconds "$duration" \
      --max-inflight "$KIND_MAX_INFLIGHT" --min-dispatch-pct "$KIND_MIN_DISPATCH_PCT" \
      --output "$pilot/$rate.json" > "$pilot/$rate.log"
    jq '{rate,offered,dropped_before_dispatch,http_codes,p95_client_millis}' "$pilot/$rate.json"
  done
  db_stats > "$pilot/after.json"
  [[ "${1:-run}" != pilot ]] || exit 0
  jq -e '(.http_codes["200"] // 0) / .seconds >= 350' "$pilot/$KIND_REQUESTS_PER_SECOND.json" >/dev/null || {
    echo "Pilot cannot sustain 350 successful responses/s. Inspect host pressure before a release." >&2
    exit 1
  }
fi
exec scripts/kind-test.sh good
