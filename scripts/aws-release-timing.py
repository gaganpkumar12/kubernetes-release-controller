#!/usr/bin/env python3
"""Calculate the demonstrated fault timeline from independent evidence."""
import argparse
import csv
from datetime import datetime
import json
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument("evidence", type=Path)
args = parser.parse_args()

def parse(timestamp):
    return datetime.fromisoformat(timestamp.replace("Z", "+00:00"))

root = args.evidence
events = json.loads((root / "audit.json").read_text())
failed = next((e for e in events if e["eventType"] == "FAIL" and e["details"].get("stage") == 5
               and "BUSINESS_COMPLETION_BREACH" in e["details"]["decision"]["reasons"]), None)
if failed is None:
    parser.error("no committed business completion failure at 5%")
with (root / "candidate-orders.csv").open(newline="") as orders_file:
    orders = list(csv.DictReader(orders_file))
stranded = [o for o in orders if not o["completed_at"] and not o["work_status"]]
if not stranded:
    parser.error("no live order independently confirmed as accepted and stranded")
first = min(parse(row["accepted_at"]) for row in stranded)
gate = parse(failed["occurredAt"])
snapshots = [json.loads(line) for line in (root / "rollout-timeline.jsonl").read_text().splitlines()]
abort = next((parse(s["observedAt"]) for s in snapshots if s["abort"] and parse(s["observedAt"]) >= gate), None)
stable = next((parse(s["observedAt"]) for s in snapshots
               if parse(s["observedAt"]) >= gate and s["albCanaryWeight"] == 0
               and s["albStableWeight"] == 100 and s["healthyStable"] > 0), None)
if abort is None or stable is None:
    parser.error("no live Rollout abort or independently verified stable ALB weights")
detection_seconds = (gate - first).total_seconds()
restoration_seconds = (stable - gate).total_seconds()
result = {
    "firstFaultyAccept": first.isoformat(),
    "gateFailAndAbortRequested": gate.isoformat(),
    "rolloutAbortObserved": abort.isoformat(),
    "albStableObserved": stable.isoformat(),
    "detectionSeconds": detection_seconds,
    "abortRequestToStableSeconds": restoration_seconds,
    "strandedLiveOrders": len(stranded),
    "qualified": 0 <= detection_seconds <= 120 and 0 <= restoration_seconds <= 60,
}
(root / "fault-timing.json").write_text(json.dumps(result, indent=2) + "\n")
print(json.dumps(result, indent=2))
raise SystemExit(0 if result["qualified"] else 1)
