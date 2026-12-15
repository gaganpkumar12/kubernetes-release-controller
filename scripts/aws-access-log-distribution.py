#!/usr/bin/env python3
"""Count completed ALB request records by actual target group and configured evidence window."""
import argparse
import gzip
from datetime import datetime
import json
from pathlib import Path
import shlex
from urllib.parse import urlsplit

parser = argparse.ArgumentParser()
parser.add_argument("--directory", type=Path, required=True)
parser.add_argument("--stable-arn", required=True)
parser.add_argument("--canary-arn", required=True)
parser.add_argument("--start", required=True)
parser.add_argument("--end", required=True)
args = parser.parse_args()

def timestamp(value):
    return datetime.fromisoformat(value.replace("Z", "+00:00"))

if not args.stable_arn.startswith("arn:") or not args.canary_arn.startswith("arn:") or args.stable_arn == args.canary_arn:
    parser.error("supply separate stable and canary target group ARNs")
start, end = timestamp(args.start), timestamp(args.end)
if start >= end:
    parser.error("end must be after start")
targets = {args.stable_arn: "stable", args.canary_arn: "canary"}
counts = {"stable": 0, "canary": 0}
for path in args.directory.rglob("*.log.gz"):
    with gzip.open(path, "rt", encoding="utf-8") as records:
        for record in records:
            fields = shlex.split(record)
            if len(fields) < 22 or fields[16] not in targets:
                continue
            attempted_at = timestamp(fields[21])
            request_line = fields[12].split()
            if (start <= attempted_at < end and len(request_line) == 3 and request_line[0] == "POST"
                    and urlsplit(request_line[1]).path == "/orders"):
                counts[targets[fields[16]]] += 1
total = sum(counts.values())
if not total:
    parser.error("no matching ALB access log records for the requested window")
print(json.dumps({"start": args.start, "end": args.end, "counts": counts,
                  "observedCanaryPercent": 100 * counts["canary"] / total}, indent=2))
