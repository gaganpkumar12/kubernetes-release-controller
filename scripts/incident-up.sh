#!/usr/bin/env bash
# A small lab that needs no GitOps controllers and never uses the default kubeconfig.
source "$(dirname "$0")/kind-common.sh"
cd "$ROOT"
umask 077
mkdir -p "$KIND_STATE"
if ! kind get clusters | grep -Fxq "$KIND_NAME"; then
  kind create cluster --name "$KIND_NAME" --image kindest/node:v1.37.0 \
    --kubeconfig "$KUBECONFIG" --wait 180s
fi
[[ -s "$KUBECONFIG" ]] || { echo "Missing isolated lab kubeconfig" >&2; exit 2; }
kube get node "$KIND_NAME-control-plane" >/dev/null
for app in orders fulfillment; do
  if [[ "${KIND_BUILD_IMAGES:-true}" == true ]]; then
    docker build -f deploy/Dockerfile --build-arg "MODULE=services/$app" -t "release-controller/$app:stable" .
  fi
done
docker image inspect postgres:18.2-alpine >/dev/null 2>&1 || docker pull postgres:18.2-alpine
load_local_images postgres:18.2-alpine release-controller/orders:stable release-controller/fulfillment:stable
