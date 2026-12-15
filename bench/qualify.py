#!/usr/bin/env python3
"""Compare one or more independent load manifests with durable PostgreSQL effects."""
import argparse
from datetime import datetime, timedelta
import json
import os
from pathlib import Path
import re
import subprocess
from urllib.parse import parse_qs, unquote, urlparse

HERE = Path(__file__).resolve().parent


def libpq_env(dsn):
    url = urlparse(dsn)
    if url.scheme not in {"postgresql", "postgres"} or url.hostname is None or not url.path[1:]:
        raise SystemExit("Database environment values must be PostgreSQL URLs")
    options = parse_qs(url.query)
    supported = {"sslmode", "sslrootcert", "sslcert", "sslkey", "connect_timeout"}
    if options.keys() - supported:
        raise SystemExit("Unsupported connection options in a database URL")
    settings = {"PGHOST": url.hostname, "PGPORT": str(url.port or 5432),
                "PGDATABASE": unquote(url.path[1:]), "PGCONNECT_TIMEOUT": "5"}
    if url.username is not None:
        settings["PGUSER"] = unquote(url.username)
    if url.password is not None:
        settings["PGPASSWORD"] = unquote(url.password)
    settings.update({"PG" + name.replace("_", "").upper(): values[0] for name, values in options.items()})
    return {**os.environ, **settings}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifests", nargs="+", type=Path)
    parser.add_argument("--cells", type=Path, required=True,
                        help="JSON object mapping cells to the names of libpq DSN environment variables")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--target", type=float, default=0)
    parser.add_argument("--min-duration", type=int, default=30)
    args = parser.parse_args()
    sources = json.loads(args.cells.read_text())
    loads = [json.loads(manifest.read_text()) for manifest in args.manifests]
    starts = [datetime.fromisoformat(load["start"].replace("Z", "+00:00")) for load in loads]
    ends = [start + timedelta(seconds=load["seconds"]) for start, load in zip(starts, loads)]
    start, end = max(starts), min(ends)
    duration = (end - start).total_seconds()
    if duration <= 0:
        raise SystemExit("Driver windows do not overlap. Use --start-at for coordinated aggregate measurements.")
    midpoint = start + timedelta(seconds=duration / 2)
    results = {}
    for load in loads:
        if not re.fullmatch(r"bench-[0-9a-f-]{36}-", load["prefix"]):
            raise SystemExit("Invalid benchmark prefix")
        for cell in load["cells"]:
            name = cell["cell"]
            if not re.fullmatch(r"[a-z0-9-]{1,63}", name):
                raise SystemExit("Invalid cell name")
            if load.get("version", 1) == 2:
                prefix = load["prefix"] + name + ":"
            elif len(loads) == 1 and len(load["cells"]) == 1:
                prefix = load["prefix"]
            else:
                raise SystemExit("Fleet evidence requires version 2 manifests with unique cell prefixes")
            dsn = os.environ.get(sources.get(name, ""), "")
            if not dsn:
                raise SystemExit(f"Missing libpq DSN for {name}")
            row = subprocess.check_output([
                "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-v", f"prefix={prefix}",
                "-v", f"started={start.isoformat()}", "-v", f"midpoint={midpoint.isoformat()}",
                "-v", f"ended={end.isoformat()}", "-f", str(HERE / "effects.sql")],
                env=libpq_env(dsn), text=True)
            evidence = json.loads(row)
            evidence["cell"] = name
            evidence["known_acknowledged"] = cell["acknowledged"]
            evidence["posted"] = cell["posted"]
            evidence["driver_p95_millis"] = load["p95_client_millis"]
            evidence["prefix"] = load["prefix"]
            evidence["completed_per_second"] = evidence["completed_during_offer"] / duration
            evidence["passes"] = (
                evidence["accepted"] >= evidence["known_acknowledged"] > 0
                and evidence["accepted"] == evidence["enqueued"] == evidence["completed"]
                == evidence["completed_within_deadline"]
                and evidence["posted"] == evidence["known_acknowledged"]
                and load["dropped_before_dispatch"] == 0
                and 0 <= evidence["driver_p95_millis"] <= 250
                and evidence["p99_completion_seconds"] is not None
                and 0 <= evidence["p99_completion_seconds"] <= 5
                and evidence["backlog_at_end"] <= evidence["backlog_at_midpoint"]
            )
            cohort_key = (name, load["prefix"])
            if cohort_key in results:
                raise SystemExit("Duplicate cell/run cohort in manifest inputs")
            results[cohort_key] = evidence
    rate = sum(cell["completed_per_second"] for cell in results.values())
    passed = duration >= args.min_duration and rate >= args.target and all(cell["passes"] for cell in results.values())
    report = {"passes": passed, "completed_per_second": rate, "seconds": duration, "target": args.target,
              "min_duration": args.min_duration, "cohorts": list(results.values())}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report))
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
