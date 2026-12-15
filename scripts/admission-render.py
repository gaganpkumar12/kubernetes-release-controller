#!/usr/bin/env python3
"""Render the signed-image policies for a single cell cluster."""
import argparse
from pathlib import Path
import re

parser = argparse.ArgumentParser()
parser.add_argument("--registry", required=True)
parser.add_argument("--workflow-ref", required=True)
parser.add_argument("--environment", required=True, choices=["sandbox", "production"])
args = parser.parse_args()
if not re.fullmatch(r"[0-9]{12}\.dkr\.ecr\.[a-z0-9-]+\.amazonaws\.com", args.registry):
    parser.error("provide an AWS ECR registry hostname")
if not re.fullmatch(r"[a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+/\.github/workflows/publish\.yml@refs/heads/[A-Za-z0-9_./-]+",
                    args.workflow_ref):
    parser.error("provide the exact protected publish.yml workflow reference")
source = Path(__file__).resolve().parents[1] / "infra" / "admission" / "policy.yaml.in"
print(source.read_text()
      .replace("__REGISTRY_REGEX__", args.registry.replace(".", "[.]"))
      .replace("__WORKFLOW_REF__", args.workflow_ref)
      .replace("__SANDBOX_REPOSITORY__", "|release-sandbox/orders-fault" if args.environment == "sandbox" else ""),
      end="")
