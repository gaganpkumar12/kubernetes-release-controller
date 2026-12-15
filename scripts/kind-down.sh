#!/usr/bin/env bash
source "$(dirname "$0")/kind-common.sh"
kind delete cluster --name "$KIND_NAME" --kubeconfig "$KUBECONFIG"

if [[ -d "$KIND_STATE" ]]; then
  archive="$(mktemp -d "$KIND_STATE/previous-run.XXXXXXXX")"
  for path in baseline-ready baseline-revision git-worktree git-server runtime.env kubeconfig; do
    if [[ -e "$KIND_STATE/$path" ]]; then
      mv "$KIND_STATE/$path" "$archive/"
    fi
  done
fi
