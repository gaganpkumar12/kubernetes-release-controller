#!/usr/bin/env bash
# Sourced by the kind harness. All writes use this isolated context.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
KIND_NAME="${KIND_NAME:-release-controller-lab}"
case "$KIND_NAME" in
  release-controller-*) ;;
  *) echo "KIND_NAME must start with release-controller-" >&2; exit 2 ;;
esac
KIND_STATE="${KIND_STATE:-$ROOT/.kind/$KIND_NAME}"
export KUBECONFIG="$KIND_STATE/kubeconfig"
WORKLOAD_NAMESPACE=release-system
GITOPS_PREFIX=kind-cell-01
GIT_URL=http://kind-git.release-system.svc.cluster.local:8080/kind.git

kube() {
  kubectl --context "kind-$KIND_NAME" "$@"
}

cell() {
  kube -n "$WORKLOAD_NAMESPACE" "$@"
}

require_tools() {
  for tool in docker git helm jq kind kubectl openssl curl tar python3 uuidgen; do
    command -v "$tool" >/dev/null || { echo "$tool is required" >&2; exit 2; }
  done
}

publish_git() {
  local staging="$KIND_STATE/git-server" expected advertised i
  mkdir -p "$staging"
  if [[ ! -d "$staging/kind.git" ]]; then
    git init --bare --initial-branch=main "$staging/kind.git" >/dev/null
  fi
  git -C "$KIND_STATE/git-worktree" push "$staging/kind.git" HEAD:refs/heads/main >/dev/null
  git --git-dir="$staging/kind.git" update-server-info
  tar -C "$staging" -czf "$staging/bundle.tgz" kind.git
  cell create configmap kind-git-bundle --from-file="bundle.tgz=$staging/bundle.tgz" \
    --dry-run=client -o yaml | cell apply --server-side -f -
  cell rollout restart deployment/kind-git
  cell rollout status deployment/kind-git --timeout=120s
  expected="$(git -C "$KIND_STATE/git-worktree" rev-parse HEAD)"
  for ((i=0; i<20; i++)); do
    advertised="$(kube --request-timeout=8s -n argocd exec deployment/argocd-repo-server \
      -c argocd-repo-server -- git -c http.lowSpeedLimit=1 -c http.lowSpeedTime=5 \
      ls-remote "$GIT_URL" refs/heads/main 2>/dev/null | awk 'NR==1 {print $1}')" || true
    [[ "$advertised" == "$expected" ]] && return 0
    sleep 2
  done
  echo "Argo CD could not read published Git commit $expected" >&2
  return 1
}

commit_git() {
  git -C "$KIND_STATE/git-worktree" -c user.name='Release controller kind' \
    -c user.email='release-controller@example.invalid' add -A
  git -C "$KIND_STATE/git-worktree" -c user.name='Release controller kind' \
    -c user.email='release-controller@example.invalid' commit -m "$1" >&2
  git -C "$KIND_STATE/git-worktree" rev-parse HEAD
}

force_sync() {
  local app="$GITOPS_PREFIX-$1" sha="$2" i state
  # The fixture serves static Git objects. Pin comparison and sync to the same commit.
  kube -n argocd patch application "$app" --type merge \
    -p "$(jq -nc --arg revision "$sha" '{spec:{source:{targetRevision:$revision}},operation:{sync:{revision:$revision,prune:false}}}')"
  kube -n argocd annotate application "$app" argocd.argoproj.io/refresh=hard --overwrite
  for ((i=0; i<90; i++)); do
    state="$(kube --request-timeout=8s -n argocd get application "$app" -o json)" || { sleep 2; continue; }
    if jq -e --arg sha "$sha" \
      '.operation==null and .status.operationState.phase=="Succeeded" and .status.operationState.syncResult.revision==$sha
       and .status.sync.status=="Synced" and .status.sync.revision==$sha' <<< "$state" >/dev/null; then
      return 0
    fi
    if jq -e --arg sha "$sha" '.operation==null and .status.operationState.operation.sync.revision==$sha
      and (.status.operationState.phase=="Error" or .status.operationState.phase=="Failed")' <<< "$state" >/dev/null; then
      jq -r '.status.operationState.message' <<< "$state" >&2
      return 1
    fi
    sleep 2
  done
  kube -n argocd get application "$app" -o yaml >&2
  return 1
}
