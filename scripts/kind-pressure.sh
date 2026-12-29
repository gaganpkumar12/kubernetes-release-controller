#!/usr/bin/env bash
# Read one kind node's cgroup v2 and Linux VM pressure counters at a low rate.
source "$(dirname "$0")/kind-common.sh"
samples="${1:-20}"
[[ "$samples" =~ ^[1-9][0-9]{0,2}$ ]] || exit 2
node="$KIND_NAME-control-plane"
owner="$(docker inspect -f '{{or (index .Config.Labels "io.x-k8s.kind.cluster") (index .Config.Labels "io.releasecontroller.compact")}}' "$node")"
[[ "$owner" == "$KIND_NAME" ]]
docker exec "$node" sh -ec '
  n=$1
  while [ "$n" -gt 0 ]; do
    date -u +%FT%TZ
    for metric in cpu io memory; do
      printf "%s " "$metric"
      head -n 1 "/proc/pressure/$metric"
    done
    grep -E "^(nr_throttled|throttled_usec|usage_usec) " /sys/fs/cgroup/cpu.stat
    grep -E "^(MemAvailable|SwapFree|SwapTotal):" /proc/meminfo
    n=$((n-1))
    if [ "$n" -gt 0 ]; then sleep 10; fi
  done
' sh "$samples"
