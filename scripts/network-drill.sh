#!/usr/bin/env bash
# Single-use Linux node on the local Docker daemon. No default kubeconfig or shared cluster.
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077
for tool in docker kubectl python3; do command -v "$tool" >/dev/null; done
endpoint="$(docker context inspect --format '{{.Endpoints.docker.Host}}')"
[[ "$endpoint" == unix://* && "${DOCKER_HOST:-unix://}" == unix://* ]] || {
  echo "Use a local Unix-socket Docker context" >&2; exit 2;
}
export KIND_NAME="release-controller-compact-net-$(python3 -c 'import secrets; print(secrets.token_hex(4))')"
export NETWORK_ENGINE="${NETWORK_ENGINE:-k3s}"
case "$NETWORK_ENGINE" in
  k3s) export KIND_COMPACT=true ;;
  kind)
    if ! command -v kind >/dev/null && [[ -x "$PWD/.local/bin/kind" ]]; then
      export PATH="$PATH:$PWD/.local/bin"
    fi
    command -v kind >/dev/null || { echo "kind is required for NETWORK_ENGINE=kind" >&2; exit 2; }
    export KIND_COMPACT=false KIND_NATIVE_IMPORT=true ;;
  *) echo "NETWORK_ENGINE must be k3s or kind" >&2; exit 2 ;;
esac
unset KIND_STATE
source scripts/kind-common.sh
[[ ! -e "$KIND_STATE" ]]
echo "Network lab: $KIND_NAME"
if [[ "${KIND_BUILD_IMAGES:-true}" == true ]]; then
  scripts/compact-images.sh --network
fi
docker image inspect postgres:18.2-alpine >/dev/null 2>&1 || docker pull postgres:18.2-alpine
docker build -t release-controller/network-probe:local scripts/network
if [[ "${NETWORK_ALERTS:-false}" == true ]]; then
  prom="${PROM_IMAGE:-prom/prometheus:v3.17.0}"
  docker image inspect "$prom" >/dev/null 2>&1 || docker pull "$prom"
  id="$(docker image inspect "$prom" --format '{{.Id}}')"
  export DRILL_PROM_IMAGE="release-controller/drill-prometheus:${id:7:12}"
  docker tag "$prom" "$DRILL_PROM_IMAGE"
fi
trap 'exit 130' INT TERM
if [[ "$NETWORK_ENGINE" == kind ]]; then
  # A preloaded kind node also contains its sandbox, CNI and CoreDNS images.
  mkdir -p "$KIND_STATE"
  trap 'kind delete cluster --name "$KIND_NAME" --kubeconfig "$KUBECONFIG"' EXIT
  kind create cluster --name "$KIND_NAME" --image kindest/node:v1.37.0 \
    --kubeconfig "$KUBECONFIG" --wait 180s
else
  trap 'scripts/compact-node.sh down' EXIT
  scripts/compact-node.sh up
fi
load_local_images postgres:18.2-alpine release-controller/orders:compact \
  release-controller/fulfillment:compact release-controller/network-probe:local
if [[ "${NETWORK_ALERTS:-false}" == true ]]; then load_local_images "$DRILL_PROM_IMAGE"; fi
release_compact_cache
kube -n kube-system rollout status deployment/coredns --timeout=180s
python3 scripts/kind-incidents.py --network
