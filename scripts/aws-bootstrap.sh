#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
source ./scripts/aws-common.sh
require_aws_cluster
: "${ENVIRONMENT:?Set sandbox or production}"
: "${ECR_REGISTRY:?Set the environment ECR hostname}"
: "${GRAFANA_PASSWORD_FILE:?Set a file containing the Grafana admin password}"
: "${PUBLISH_WORKFLOW_REF:?Set owner/repo/.github/workflows/publish.yml@refs/heads/main}"
test "$ECR_REGISTRY" = "$AWS_ACCOUNT_ID.dkr.ecr.$AWS_REGION.amazonaws.com"
vpc=$(aws eks describe-cluster --name "$AWS_CLUSTER" --query cluster.resourcesVpcConfig.vpcId --output text)
kub=(kubectl --context "$KUBE_CONTEXT")
deploy=(helm --kube-context "$KUBE_CONTEXT" upgrade --install --atomic --timeout 15m)
"${kub[@]}" create namespace release-system --dry-run=client -o yaml | "${kub[@]}" apply -f -
"${kub[@]}" label namespace release-system elbv2.k8s.aws/pod-readiness-gate-inject=enabled --overwrite
"${deploy[@]}" aws-load-balancer-controller aws-load-balancer-controller \
  --repo https://aws.github.io/eks-charts --version 3.3.0 -n kube-system \
  --set "clusterName=$AWS_CLUSTER,region=$AWS_REGION,vpcId=$vpc" \
  --set serviceAccount.name=aws-load-balancer-controller \
  --set enableServiceMutatorWebhook=false \
  --set controllerConfig.featureGates.ALBGatewayAPI=false,controllerConfig.featureGates.NLBGatewayAPI=false,controllerConfig.featureGates.GatewayListenerSet=false
"${deploy[@]}" argo-rollouts argo-rollouts \
  --repo https://argoproj.github.io/argo-helm --version 2.43.12 -n argo-rollouts --create-namespace \
  --set serviceAccount.name=argo-rollouts --set controller.awsVerifyTargetGroup=true \
  --set "controller.extraEnv[0].name=AWS_REGION,controller.extraEnv[0].value=$AWS_REGION"
"${deploy[@]}" argocd argo-cd \
  --repo https://argoproj.github.io/argo-helm --version 10.20.9 -n argocd --create-namespace
"${deploy[@]}" kyverno kyverno \
  --repo https://kyverno.github.io/kyverno --version 3.8.2 -n kyverno --create-namespace \
  --set admissionController.replicas=3 \
  --set admissionController.rbac.serviceAccount.name=kyverno-admission-controller
"${kub[@]}" wait --for=condition=Established \
  crd/namespacedimagevalidatingpolicies.policies.kyverno.io --timeout=120s
./scripts/admission-render.py --registry "$ECR_REGISTRY" --workflow-ref "$PUBLISH_WORKFLOW_REF" \
  --environment "$ENVIRONMENT" | "${kub[@]}" apply -f -
"${kub[@]}" apply -f infra/platform/storage-class.yaml
"${kub[@]}" create namespace monitoring --dry-run=client -o yaml | "${kub[@]}" apply -f -
"${kub[@]}" -n monitoring create secret generic release-grafana-admin \
  --from-file="password=$GRAFANA_PASSWORD_FILE" --dry-run=client -o yaml | "${kub[@]}" apply -f -
"${deploy[@]}" release-monitoring deploy/charts/observability -n monitoring --create-namespace \
  --set "prometheus.retention=${PROMETHEUS_RETENTION:-3d}" --set prometheus.storageClass=release-observability-gp3 \
  --set "prometheus.storageSize=${PROMETHEUS_STORAGE_SIZE:-20Gi}" --set grafana.adminSecret=release-grafana-admin
"${deploy[@]}" metrics-server metrics-server --repo https://kubernetes-sigs.github.io/metrics-server \
  --version 3.14.0 -n kube-system
