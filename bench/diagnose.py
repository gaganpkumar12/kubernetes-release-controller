#!/usr/bin/env python3
"""Summarize load, router logs and policy observations without changing a release decision."""
import argparse
from collections import Counter, defaultdict
from datetime import datetime, timezone
import gzip
import json
import re
from pathlib import Path


def traffic(manifest):
    posted = sum(c["posted"] for c in manifest["cells"])
    drops = manifest["dropped_before_dispatch"]
    if posted + drops != manifest["offered"] or posted != sum(manifest["http_codes"].values()):
        raise ValueError("Load totals do not reconcile")
    split = "windows" in manifest
    if split:
        parts = Counter()
        for w in manifest["windows"]:
            if min(w[k] for k in ("offered", "late", "inflight_full", "posted", "http_200")) < 0:
                raise ValueError("Negative counter")
            if w["posted"] + w["late"] + w["inflight_full"] != w["offered"]:
                raise ValueError("Window totals do not reconcile")
            parts.update({k: w[k] for k in ("late", "inflight_full", "posted", "http_200")})
        if (parts["late"] + parts["inflight_full"] != drops or parts["posted"] != posted
                or parts["late"] != manifest["dropped_late"]
                or parts["inflight_full"] != manifest["dropped_inflight_full"]
                or parts["http_200"] != manifest["http_codes"].get("200", 0)):
            raise ValueError("Window and run counters disagree")
    return {"prefix": manifest.get("prefix"), "offered": manifest["offered"], "posted": posted, "dropped": drops,
            "late": manifest.get("dropped_late"), "inflight_full": manifest.get("dropped_inflight_full"),
            "client_http_codes": manifest["http_codes"], "capacity_stop": manifest.get("capacity_stop", False),
            "p95_client_ms": manifest["p95_client_millis"]}


def decisions(events, stage):
    windows = []
    for event in events:
        d = event["details"]
        kind = event.get("eventType", event.get("event_type"))
        if kind not in ("WAIT", "FAIL", "PASS") or d.get("stage") != stage:
            continue
        evidence = d.get("evidence") or {}
        candidate, stable = evidence.get("canary") or {}, evidence.get("stable") or {}
        n, s = candidate.get("attempts"), stable.get("attempts")
        windows.append({"end": evidence.get("end"), "decision": kind,
                        "reasons": d.get("decision", {}).get("reasons", []),
                        "canary_count": n, "stable_count": s,
                        "canary_p95_ms": candidate.get("p95Millis"), "stable_p95_ms": stable.get("p95Millis"),
                        "both_counts_sufficient": min(n or 0, s or 0) >= 500,
                        "candidate_gap": max(0, 500 - n) if n is not None else None})
    return windows


def report(loads, stage, events=None, router=None):
    drivers = [traffic(load) for load in loads]
    posted = sum(d["posted"] for d in drivers)
    result = {"stage": stage, "drivers": drivers, "posted": posted,
              "offered": sum(d["offered"] for d in drivers),
              "expected_route_rps_for_500_candidates": round(500 / (stage / 100 * 30), 2)}
    if router is not None:
        count = sum(router.values())
        canary = sum(v for k, v in router.items() if k and "orders-canary-" in k)
        result.update(router_observed=count, dispatch_minus_router=posted - count,
                      candidate_share_pct=round(100 * canary / count, 3) if count else None)
    if events is not None:
        result["windows"] = decisions(events, stage)
    return result


def bucket(timestamp):
    # Traefik writes nanosecond timestamps. Python 3.9 accepts at most six fractional digits.
    whole_seconds = re.sub(r"\.\d+", "", timestamp)
    instant = datetime.fromisoformat(whole_seconds.replace("Z", "+00:00")).astimezone(timezone.utc)
    return instant.replace(second=instant.second // 30 * 30, microsecond=0).isoformat().replace("+00:00", "Z")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("loads", nargs="+", type=Path)
    parser.add_argument("--stage", choices=(5, 25, 100), type=int, default=5)
    parser.add_argument("--audit", type=Path)
    parser.add_argument("--router", type=Path, help="Traefik JSONL or .gz restricted to the same run")
    args = parser.parse_args()
    loads = [json.loads(p.read_text()) for p in args.loads]
    prefixes = {load["prefix"] for load in loads}
    if len(prefixes) != len(loads):
        parser.error("Use each load prefix only once")
    counts = None
    statuses = Counter()
    routed = defaultdict(Counter)
    tagged = any("windows" in load for load in loads)
    if args.router:
        counts = Counter()
        opener = gzip.open if args.router.suffix == ".gz" else open
        with opener(args.router, "rt") as lines:
            for line in lines:
                row = json.loads(line)
                run = row.get("request_X-Release-Lab-Run")
                if (run or tagged) and run not in prefixes:
                    continue
                if (row["RequestMethod"] == "POST" and row["RequestPath"] == "/orders" and
                        row.get("request_X-Release-Lab-Stage") == f"load-{args.stage}"):
                    counts[row["ServiceName"]] += 1
                    statuses[str(row["DownstreamStatus"])] += 1
                    if row.get("StartUTC"):
                        window = routed[bucket(row["StartUTC"])]
                        window["total"] += 1
                        if "orders-canary-" in (row.get("ServiceName") or ""):
                            window["candidate"] += 1
    events = json.loads(args.audit.read_text()) if args.audit else None
    result = report(loads, args.stage, events, counts)
    if counts is not None:
        result["router_http_codes"] = dict(statuses)
        result["router_windows"] = [
            {"start": start, "routed": row["total"], "candidate": row["candidate"],
             "expected_candidate_at_weight": round(row["total"] * args.stage / 100, 2)}
            for start, row in sorted(routed.items())]
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
