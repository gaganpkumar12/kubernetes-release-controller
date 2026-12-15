#!/usr/bin/env bash
source "$(dirname "$0")/kind-common.sh"
require_tools
umask 077
mkdir -p "$KIND_STATE"
cd "$ROOT"

if ! kind get clusters | grep -Fxq "$KIND_NAME"; then
  kind create cluster --name "$KIND_NAME" --image kindest/node:v1.37.0 \
    --config deploy/kind/cluster.yaml --kubeconfig "$KUBECONFIG" --wait 180s
elif [[ ! -s "$KUBECONFIG" ]]; then
  echo "Existing cluster lacks this harness kubeconfig" >&2
  exit 2
fi

kube -n kube-system wait --for=condition=Ready --timeout=120s \
  "pod/kube-controller-manager-$KIND_NAME-control-plane" "pod/kube-scheduler-$KIND_NAME-control-plane"
for namespace in argo-rollouts argocd "$WORKLOAD_NAMESPACE"; do
  kube create namespace "$namespace" --dry-run=client -o yaml | kube apply -f -
done
rollouts_image="$(kube -n argo-rollouts get deployment argo-rollouts -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null || true)"
if [[ "$rollouts_image" != quay.io/argoproj/argo-rollouts:v1.10.2 ]]; then
  curl --max-time 60 --retry 2 -fsSL https://github.com/argoproj/argo-rollouts/releases/download/v1.10.2/install.yaml \
    | kube -n argo-rollouts apply --server-side -f -
fi
argocd_image="$(kube -n argocd get deployment argocd-repo-server -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null || true)"
if [[ "$argocd_image" != quay.io/argoproj/argocd:v3.6.6 ]]; then
  curl --max-time 60 --retry 2 -fsSL https://raw.githubusercontent.com/argoproj/argo-cd/v3.6.6/manifests/core-install.yaml \
    | kube -n argocd apply --server-side -f -
fi
kube wait --for=condition=Established crd/rollouts.argoproj.io crd/applications.argoproj.io --timeout=120s
traefik_chart="$KIND_STATE/traefik-43.2.0.tgz"
if [[ ! -f "$traefik_chart" ]]; then
  curl --max-time 60 --retry 2 -fsSL https://traefik.github.io/charts/traefik/traefik-43.2.0.tgz -o "$traefik_chart.tmp"
  mv "$traefik_chart.tmp" "$traefik_chart"
fi
traefik_hash="$(openssl dgst -sha256 "$traefik_chart" | awk '{print $NF}')"
if [[ "$traefik_hash" != 986772bf983897d8caef5bbe0e1b0672d14ab3fcf5ab74ff5c21be69307ada71 ]]; then
  echo "Traefik chart integrity check failed" >&2
  exit 1
fi
helm upgrade --install traefik "$traefik_chart" \
  --namespace traefik --create-namespace -f deploy/kind/traefik-values.yaml --timeout 4m
helm upgrade --install release-monitoring deploy/charts/observability \
  --namespace monitoring --create-namespace --timeout 4m \
  --set "grafana.enabled=${KIND_GRAFANA_ENABLED:-true}"
kube -n traefik rollout status deployment/traefik --timeout=180s
kube -n monitoring rollout status deployment/prometheus --timeout=180s
if [[ "${KIND_GRAFANA_ENABLED:-true}" == true ]]; then
  kube -n monitoring rollout status deployment/grafana --timeout=180s
fi
kube -n argo-rollouts rollout status deployment/argo-rollouts --timeout=180s
kube -n argocd rollout status deployment/argocd-repo-server --timeout=180s

# Bootstrap each route once. Rollouts owns backend weights for the life of the lab.
for app in orders fulfillment; do
  route="$(cell get traefikservice "$app-traffic" --ignore-not-found -o name)"
  if [[ -z "$route" ]]; then
    cat <<YAML | cell create -f -
apiVersion: traefik.io/v1alpha1
kind: TraefikService
metadata:
  name: $app-traffic
spec:
  weighted:
    services:
      - {name: $app-stable, port: 8080, weight: 100}
      - {name: $app-canary, port: 8080, weight: 0}
YAML
  fi
done

if [[ ! -f "$KIND_STATE/runtime.env" ]]; then
  {
    for key in DB_PASSWORD PROBE_TOKEN RELEASE_TOKEN GATE_TOKEN OPERATOR_TOKEN OBSERVER_TOKEN REPAIR_TOKEN; do
      printf '%s=%s\n' "$key" "$(openssl rand -hex 24)"
    done
  } > "$KIND_STATE/runtime.env"
fi
source "$KIND_STATE/runtime.env"
for kind_db in data control; do
  if [[ "$kind_db" == data ]]; then db=release_orders; else db=release_control; fi
  cell create secret generic "release-$kind_db-db" \
    --from-literal="url=jdbc:postgresql://postgres:5432/$db" --from-literal=username=release_demo \
    --from-literal="password=$DB_PASSWORD" --dry-run=client -o yaml | cell apply -f -
done
cell create secret generic release-auth \
  --from-literal="probe-token=$PROBE_TOKEN" --from-literal="release-token=$RELEASE_TOKEN" \
  --from-literal="gate-token=$GATE_TOKEN" --from-literal="operator-token=$OPERATOR_TOKEN" \
  --from-literal="observer-token=$OBSERVER_TOKEN" --dry-run=client -o yaml | cell apply -f -
if [[ -z "${REPAIR_TOKEN:-}" ]]; then
  REPAIR_TOKEN="$(openssl rand -hex 24)"
  printf 'REPAIR_TOKEN=%s\n' "$REPAIR_TOKEN" >> "$KIND_STATE/runtime.env"
fi
cell create secret generic release-repair --from-literal="repair-token=$REPAIR_TOKEN" \
  --dry-run=client -o yaml | cell apply -f -
cell apply -f deploy/kind/postgres.yaml -f deploy/kind/git.yaml
cell rollout status statefulset/postgres --timeout=180s
cell rollout status deployment/kind-git --timeout=120s

if [[ -f "$KIND_STATE/baseline-ready" ]]; then
  echo "Existing fixture retained at $KIND_STATE/git-worktree"
  exit 0
fi

if [[ ! -d "$KIND_STATE/git-worktree/.git" && "${KIND_BUILD_IMAGES:-true}" == true ]]; then
  for app in orders fulfillment control-plane; do
    if [[ "$app" == control-plane ]]; then module=control-plane; else module="services/$app"; fi
    docker build -f deploy/Dockerfile --build-arg "MODULE=$module" -t "release-controller/$app:stable" .
  done
  docker build -f deploy/Dockerfile --build-arg MODULE=services/orders --build-arg SANDBOX_FAULT=true \
    -t release-controller/orders:bad .
  tmp="$(mktemp -d "$KIND_STATE/good-image.XXXXXXXX")"
  cat > "$tmp/Dockerfile" <<'DOCKER'
FROM release-controller/orders:stable
LABEL io.releasecontroller.scenario="healthy-candidate"
DOCKER
  docker build -t release-controller/orders:good "$tmp"
  rm -r "$tmp"
fi
kind load docker-image --name "$KIND_NAME" release-controller/orders:stable release-controller/orders:bad \
  release-controller/orders:good release-controller/fulfillment:stable release-controller/control-plane:stable

fixture="$KIND_STATE/git-worktree"
if [[ ! -f "$KIND_STATE/baseline-revision" ]]; then
  mkdir -p "$fixture/deploy" "$fixture/gitops/envs"
  cp -R deploy/charts "$fixture/deploy/charts"
  cp -R gitops/envs/kind "$fixture/gitops/envs/kind"
  git init --initial-branch=main "$fixture" >/dev/null
  for app in orders fulfillment control-plane; do
    digest="$(docker image inspect "release-controller/$app:stable" --format '{{.Id}}')"
    values="$fixture/gitops/envs/kind/$app.yaml"
    sed "s|  revision: \"\"|  revision: \"$digest\"|" "$values" > "$values.tmp"
    mv "$values.tmp" "$values"
    helm dependency build "$fixture/deploy/charts/$app"
  done
  control_values="$fixture/gitops/envs/kind/control-plane.yaml"
  sed 's/applicationPrefix: ""/applicationPrefix: kind-cell-01/' "$control_values" > "$control_values.tmp"
  mv "$control_values.tmp" "$control_values"
  sha="$(commit_git 'Bootstrap immutable local image identities')"
  printf '%s\n' "$sha" > "$KIND_STATE/baseline-revision"
else
  sha="$(cat "$KIND_STATE/baseline-revision")"
fi
publish_git
helm upgrade --install release-gitops deploy/charts/gitops -n argocd \
  --set-string "repository=$GIT_URL" --set-string "applicationPrefix=$GITOPS_PREFIX" \
  --set-string "ref=$sha" \
  --set environment=kind --set routingMode=traefik
force_sync control-plane "$sha"
force_sync orders "$sha"
force_sync fulfillment "$sha"
cell rollout status deployment/control-plane --timeout=240s
cell wait --for=jsonpath='{.status.phase}'=Healthy rollout/orders rollout/fulfillment --timeout=240s
touch "$KIND_STATE/baseline-ready"
printf 'Local cluster ready in %s\n' "$KIND_STATE"
