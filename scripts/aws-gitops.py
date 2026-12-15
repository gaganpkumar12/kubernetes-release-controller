#!/usr/bin/env python3
"""Prepare one target's GitOps promotion or restore its recorded prior values."""
import argparse
import json
from pathlib import Path
import re
import subprocess
import uuid

import yaml

parser = argparse.ArgumentParser()
parser.add_argument("mode", choices=["promote", "revert"])
parser.add_argument("environment", choices=["sandbox", "production"])
parser.add_argument("application", choices=["orders", "fulfillment"])
parser.add_argument("release_id", type=uuid.UUID)
parser.add_argument("--registry", required=True)
parser.add_argument("--image")
parser.add_argument("--previous-gitops-sha")
parser.add_argument("--policy", default="standard-v1", choices=["standard-v1", "benchmark-v1"])
args = parser.parse_args()

if not re.fullmatch(r"[0-9]{12}\.dkr\.ecr\.[a-z0-9-]+\.amazonaws\.com", args.registry):
    parser.error("AWS ECR registry hostname required")
root = Path(__file__).resolve().parents[1]
release_id = str(args.release_id)
overlay = root / "gitops" / "envs" / args.environment / f"{args.application}.yaml"
release_file = root / "gitops" / "releases" / args.environment / f"{release_id}.json"
values = yaml.safe_load(overlay.read_text())

def validate_image(image, permit_fault=False):
    repo, separator, digest = image.partition("@")
    allowed = {f"{args.registry}/release-controller/{args.application}"}
    if permit_fault and args.environment == "sandbox" and args.application == "orders":
        allowed.add(f"{args.registry}/release-sandbox/orders-fault")
    if not separator or repo not in allowed or not re.fullmatch(r"sha256:[0-9a-f]{64}", digest):
        parser.error("image must be a digest in an allowed environment and workload repository")
    return {"repository": repo, "digest": digest}

current_image = {key: values["image"][key] for key in ("repository", "digest")}
current_release = dict(values.get("release") or {})
if args.mode == "promote":
    if release_file.exists() or not args.image or not re.fullmatch(r"[0-9a-f]{40}", args.previous_gitops_sha or ""):
        parser.error("provide candidate image, exact previously synced Git SHA, and a fresh release UUID")
    old_values = subprocess.check_output(
        ["git", "show", f"{args.previous_gitops_sha}:{overlay.relative_to(root)}"], cwd=root, text=True)
    old_image = yaml.safe_load(old_values)["image"]
    if {key: old_image[key] for key in ("repository", "digest")} != current_image:
        parser.error("previous GitOps commit does not describe the stable image in the target overlay")
    candidate = validate_image(args.image, permit_fault=True)
    previous = validate_image(f"{current_image['repository']}@{current_image['digest']}")
    if previous == candidate:
        parser.error("the candidate is already in the overlay")
    release = {**current_release, "id": release_id, "gitopsSha": "",
               "policyMode": "benchmark" if args.policy == "benchmark-v1" else "demo"}
    record = {
        "releaseId": release_id,
        "environment": args.environment,
        "application": args.application,
        "candidateImage": candidate,
        "previousImage": previous,
        "previousRelease": current_release,
        "previousGitopsSha": args.previous_gitops_sha,
        "policyVersion": args.policy,
    }
    release_file.parent.mkdir(parents=True, exist_ok=True)
    release_file.write_text(json.dumps(record, indent=2) + "\n")
else:
    record = json.loads(release_file.read_text())
    if (record["releaseId"] != release_id or record["environment"] != args.environment
            or record["application"] != args.application or record["candidateImage"] != current_image
            or current_release.get("id") != release_id):
        parser.error("the failed release is no longer the desired revision for this application")
    candidate = validate_image(f"{record['previousImage']['repository']}@{record['previousImage']['digest']}")
    if args.image and validate_image(args.image) != candidate:
        parser.error("the signed rollback digest differs from the recorded known-good digest")
    release = record["previousRelease"]

values["release"] = release
values["image"].update(candidate)
overlay.write_text(yaml.safe_dump(values, sort_keys=False))
