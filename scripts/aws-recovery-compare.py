#!/usr/bin/env python3
"""Produce the affected-order and audit event disposition inventory."""
import argparse
import csv
import json
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument("evidence", type=Path)
args = parser.parse_args()

def rows(name, key):
    with (args.evidence / name).open(newline="") as source:
        return {row[key]: row for row in csv.DictReader(source)}

def compare(source, recovered):
    return {
        "missing": sorted(source.keys() - recovered.keys()),
        "unexpected": sorted(recovered.keys() - source.keys()),
        "different": sorted(key for key in source.keys() & recovered.keys() if source[key] != recovered[key]),
    }

live_orders = rows("source-orders.csv", "order_id")
restored_orders = rows("recovered-orders.csv", "order_id")
live_audit = rows("source-audit.csv", "event_id")
restored_audit = rows("recovered-audit.csv", "event_id")
if not live_orders or not live_audit:
    parser.error("an empty source interval cannot verify recovery of orders and audit events")
report = {
    "orders": compare(live_orders, restored_orders),
    "audit": compare(live_audit, restored_audit),
    "unfulfilledRestoredOrders": sorted(row["order_id"] for row in restored_orders.values() if not row["completed_at"]),
    "latestRecoveredAcceptance": max((row["accepted_at"] for row in restored_orders.values()), default=None),
    "latestRecoveredAuditEvent": max((row["occurred_at"] for row in restored_audit.values()), default=None),
    "sourceOrders": len(live_orders),
    "sourceAuditEvents": len(live_audit),
}
(args.evidence / "comparison.json").write_text(json.dumps(report, indent=2) + "\n")
print(json.dumps(report, indent=2))
if any(report["orders"].values()) or any(report["audit"].values()) or report["unfulfilledRestoredOrders"]:
    raise SystemExit(1)
