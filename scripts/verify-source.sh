#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mvn -B -ntp -DskipTests package
for script in scripts/*.sh bench/*.sh; do bash -n "$script"; done
python3 - <<'PY'
import ast
from pathlib import Path
for top in ("scripts", "bench"):
    for path in Path(top).glob("*.py"):
        ast.parse(path.read_text(), filename=str(path))
PY
classes="$(mktemp -d "${TMPDIR:-/tmp}/release-bench-classes.XXXXXXXX")"
trap 'rm -rf "$classes"' EXIT
javac -d "$classes" bench/OpenLoop.java
if command -v helm >/dev/null; then
  for chart in orders fulfillment control-plane; do
    helm lint "deploy/charts/$chart" -f "gitops/envs/kind/$chart.yaml" \
      --set-string image.revision="sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
  done
  helm lint deploy/charts/gitops --set-string repository=https://git.example.invalid/release-controller.git
  helm lint deploy/charts/observability
fi
if command -v terraform >/dev/null; then
  terraform -chdir=infra/terraform fmt -check -recursive
fi
if command -v actionlint >/dev/null; then
  actionlint .github/workflows/*.yml
fi
