#!/usr/bin/env python3
"""Keep only tagged orders traffic and a small allowlist of Traefik fields."""
import json
import sys

for line in sys.stdin:
    try:
        row = json.loads(line)
    except json.JSONDecodeError:
        continue
    if not isinstance(row, dict) or row.get("RequestMethod") != "POST" or row.get("RequestPath") != "/orders":
        continue
    if row.get("request_X-Release-Lab-Stage") not in {"load-5", "load-25", "load-100"}:
        continue
    fields = ("StartUTC", "RequestMethod", "RequestPath", "ServiceName", "DownstreamStatus",
              "request_X-Release-Lab-Stage", "request_X-Release-Lab-Run")
    print(json.dumps({key: row.get(key) for key in fields}, separators=(",", ":")))
