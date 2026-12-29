#!/usr/bin/env python3
"""Offline review of this repository's initial student sandbox plan. No AWS calls."""
from collections import Counter
import json
import sys


def review(plan):
    inputs = plan.get("variables", {})
    problems = []
    if inputs.get("environment", {}).get("value") != "sandbox":
        problems.append("Expected the sandbox environment")
    if inputs.get("capacity_profile", {}).get("value") != "student":
        problems.append("Expected the single-NAT student profile")
    if plan.get("errored") or plan.get("complete") is False or plan.get("deferred_changes"):
        problems.append("The plan is incomplete or errored")
    counts = Counter()
    actions = Counter()
    databases = set()
    for entry in plan.get("resource_changes", []):
        if entry.get("mode") != "managed":
            continue
        change = entry["change"]
        action = change["actions"]
        actions["/".join(action)] += 1
        if action not in (["create"], ["no-op"]):
            problems.append("Initial deployment contains a mutation or removal")
        after = change.get("after")
        if not after:
            continue
        kind = entry["type"]
        counts[kind] += 1
        if kind != "aws_db_instance":
            continue
        databases.add(after.get("db_name"))
        required = {"engine": "postgres", "multi_az": False, "storage_encrypted": True,
                    "publicly_accessible": False, "manage_master_user_password": True,
                    "deletion_protection": True}
        for field, expected in required.items():
            if after.get(field) != expected or change.get("after_unknown", {}).get(field):
                problems.append("Check RDS setting " + field)
        if (after.get("backup_retention_period") or 0) < 14:
            problems.append("Expected at least 14 days of backups")
    expected = {"aws_eks_cluster": 1, "aws_vpc": 1, "aws_nat_gateway": 1, "aws_db_instance": 2}
    for kind, n in expected.items():
        if counts[kind] != n:
            problems.append(f"Expected {n} {kind} resources")
    if databases != {"orders", "releases"}:
        problems.append("Missing separate orders and release databases")
    return {"profile_checks_passed": not problems, "checks": sorted(set(problems)),
            "inventory": {k: counts[k] for k in expected}, "managed_actions": dict(actions)}


if __name__ == "__main__":
    try:
        result = review(json.load(sys.stdin))
    except (ValueError, KeyError, TypeError, AttributeError):
        sys.exit("Unable to review plan JSON. Pipe terraform show -json for a saved plan to stdin.")
    print(json.dumps(result, indent=2))
    sys.exit(0 if result["profile_checks_passed"] else 1)
