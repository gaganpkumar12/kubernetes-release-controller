#!/usr/bin/env bash
# shellcheck shell=bash
# Shared by cloud scripts. Verify requested account, region, cluster and local context first.
require_aws_cluster() {
  : "${AWS_ACCOUNT_ID:?Set the intended AWS account ID}"
  : "${AWS_REGION:?Set the intended AWS region}"
  : "${AWS_CLUSTER:?Set the intended EKS cluster name}"
  : "${KUBE_CONTEXT:?Set the explicit kube context for that EKS cluster}"
  local account expected_server actual_server
  account=$(aws sts get-caller-identity --query Account --output text)
  if [[ "$account" != "$AWS_ACCOUNT_ID" ]]; then
    echo "AWS caller account differs from AWS_ACCOUNT_ID" >&2
    return 2
  fi
  expected_server=$(aws eks describe-cluster --region "$AWS_REGION" --name "$AWS_CLUSTER" --query cluster.endpoint --output text)
  actual_server=$(kubectl --context "$KUBE_CONTEXT" config view --minify -o jsonpath='{.clusters[0].cluster.server}')
  if [[ "$expected_server" != "$actual_server" || "$actual_server" != https://* ]]; then
    echo "KUBE_CONTEXT does not address the identified EKS cluster" >&2
    return 2
  fi
  export AWS_DEFAULT_REGION="$AWS_REGION"
}
