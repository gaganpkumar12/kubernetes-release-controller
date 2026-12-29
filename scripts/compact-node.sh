#!/usr/bin/env bash
# Disposable K3s node. The kind-* context name lets the existing harness use the same isolated kubeconfig.
source "$(dirname "$0")/kind-common.sh"
umask 077
node="$KIND_NAME-control-plane"
[[ "$KIND_NAME" =~ ^release-controller-compact[a-z0-9-]*$ ]] || { echo "Use a separate release-controller-compact* name" >&2; exit 2; }
owner="$(docker inspect --type container -f '{{index .Config.Labels "io.releasecontroller.compact"}}' "$node" 2>/dev/null || true)"
if [[ -n "$owner" && "$owner" != "$KIND_NAME" ]]; then echo "Unrelated container at $node" >&2; exit 2; fi
case "${1:-up}" in
  down)
    if [[ "$owner" == "$KIND_NAME" ]]; then docker rm -fv "$node"; fi
    if [[ -d "$KIND_STATE" ]]; then
      archive="$(mktemp -d "$KIND_STATE/previous-run.XXXXXXXX")"
      for f in baseline-ready baseline-revision git-worktree git-server kubeconfig runtime.env; do
        if [[ -e "$KIND_STATE/$f" ]]; then mv "$KIND_STATE/$f" "$archive/"; fi
      done
    fi
    exit ;;
  up) ;;
  *) exit 2 ;;
esac
mkdir -p "$KIND_STATE"
if [[ -z "$owner" ]]; then
  [[ ! -e "$KUBECONFIG" && ! -e "$KIND_STATE/baseline-ready" ]] || { echo "Use a fresh compact lab name" >&2; exit 2; }
  docker run -d --name "$node" --hostname "$node" --privileged --label "io.releasecontroller.compact=$KIND_NAME" \
    -p 127.0.0.1::6443 -p 127.0.0.1::30800 --tmpfs /run \
    -e GOMAXPROCS=2 -v /var/lib/rancher/k3s -v /var/lib/kubelet \
    rancher/k3s:v1.37.3-k3s1 server --tls-san 127.0.0.1 --disable=traefik --disable=servicelb \
      --disable=metrics-server --disable-network-policy --disable=helm-controller
fi
api="$(docker port "$node" 6443/tcp)"
[[ "$api" =~ ^127\.0\.0\.1:[0-9]+$ ]]
for i in {1..90}; do
  if docker exec "$node" cat /etc/rancher/k3s/k3s.yaml > "$KUBECONFIG.tmp" 2>/dev/null && grep -q 'current-context: default' "$KUBECONFIG.tmp"; then
    sed "s@https://127.0.0.1:6443@https://$api@g" "$KUBECONFIG.tmp" > "$KUBECONFIG"
    rm -f "$KUBECONFIG.tmp"
    kubectl config rename-context default "kind-$KIND_NAME"
    break
  fi
  sleep 2
done
for i in {1..90}; do
  if kube --request-timeout=5s get node "$node" >/dev/null 2>&1; then
    kube wait node/"$node" --for=condition=Ready --timeout=160s
    exit 0
  fi
  sleep 2
done
exit 1
