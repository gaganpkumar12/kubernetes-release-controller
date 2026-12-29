#!/usr/bin/env python3
"""Paired native trials. Keep capacity and SQL durability fixed, vary one parameter."""
import argparse
from datetime import datetime, timezone
import importlib.util
import json
import os
import re
from pathlib import Path
import statistics
import subprocess
import tempfile
import time
from urllib.request import urlopen

ROOT = Path(__file__).resolve().parents[1]
module = importlib.util.spec_from_file_location("data_local", ROOT / "scripts/data-local.py")
data = importlib.util.module_from_spec(module)
module.loader.exec_module(data)


def server_latency(before, after):
    """Upper bound for p95 from cumulative Micrometer buckets, excluding warm-up."""
    if not before or set(before) != set(after) or "+Inf" not in before:
        return None
    counts = {float(k): after[k] - v for k, v in before.items()}
    total = counts[float("inf")]
    ordered = sorted(counts.items())
    values = [v for _, v in ordered]
    if total <= 0 or min(values) < 0 or values != sorted(values):
        return None
    upper = next(k for k, count in ordered if count >= total * .95)
    return {"observed": total, "p95_upper_ms": None if upper == float("inf") else round(upper * 1000, 3)}


def sample(cell):
    # Snapshot gauges, not a count of every wait. Exclude our own PostgreSQL backend.
    sql = """
        SELECT json_build_object(
          'lock_waiters', count(*) FILTER (WHERE wait_event_type='Lock'),
          'io_waiters', count(*) FILTER (WHERE wait_event_type='IO'),
          'active', count(*) FILTER (WHERE state='active'),
          'queue', (SELECT count(*) FROM orders.fulfillment_work WHERE lane='live' AND status<>'COMPLETED'))
        FROM pg_stat_activity WHERE datname=current_database() AND pid<>pg_backend_pid()
    """
    row = json.loads(cell.psql("-c", sql))
    row["at"] = datetime.now(timezone.utc).isoformat()
    buckets = {}
    with urlopen(f"http://127.0.0.1:{cell.order_port}/actuator/prometheus", timeout=4) as response:
        for line in response.read().decode().splitlines():
            if line.startswith("orders_http_request_duration_seconds_bucket{"):
                bound = re.search(r'\ble="([^"]+)"', line)
                if bound:
                    key = bound.group(1)
                    buckets[key] = buckets.get(key, 0) + int(float(line.split()[-1]))
            for key in ("hikaricp_connections_pending", "hikaricp_connections_active",
                        "hikaricp_connections_acquire_seconds_sum", "hikaricp_connections_acquire_seconds_count"):
                if line.startswith(key + "{"):
                    row[key] = float(line.split()[-1])
    row['orders_buckets'] = buckets
    return row


def trial(cell, directory, args, value):
    poll = value if args.vary == "poll" else args.fixed_poll_ms
    limit = value if args.vary == "inflight" else 120
    directory.mkdir(parents=True)
    cell.start_database()
    cell.start("orders", "orders", cell.order_port, "bench-orders")
    cell.start("worker", "fulfillment", cell.worker_port, "bench-worker", WORKER_POLL_MS=str(poll))
    cell.submit("warmup")
    cell.wait_effect("warmup", "bench-worker", deadline_seconds=30)
    command = ["java", "-cp", str(cell.scratch), "OpenLoop",
               "--target", f"local=http://127.0.0.1:{cell.order_port}",
               "--max-inflight", str(limit), "--rate", str(args.rate)]
    data.run(*command, "--seconds", str(args.warmup), stdout=subprocess.DEVNULL)
    manifest = directory / "load.json"
    if args.preconnect:
        command.extend(["--preconnect", "readiness"])
    snapshots = [sample(cell)]
    with subprocess.Popen([*command, "--seconds", str(args.seconds), "--output", str(manifest)],
                          stdout=subprocess.DEVNULL) as client:
        try:
            while client.poll() is None:
                snapshots.append(sample(cell))
                time.sleep(1)
        except BaseException:
            client.kill()
            raise
        if client.returncode:
            raise RuntimeError("Load generator failed")
    snapshots.append(sample(cell))
    (directory / "samples.json").write_text(json.dumps(snapshots, indent=2) + "\n")
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline and sample(cell)["queue"]:
        time.sleep(.2)
    (directory / "cells.json").write_text('{"local":"LOCAL_BENCH_DSN"}\n')
    result = directory / "goodput.json"
    status = subprocess.run(["python3", str(ROOT / "bench/qualify.py"), str(manifest),
                             "--cells", str(directory / "cells.json"), "--output", str(result),
                             "--min-duration", str(args.seconds)], stdout=subprocess.DEVNULL,
                            env={**os.environ, "LOCAL_BENCH_DSN": f"postgresql://postgres@127.0.0.1:{cell.db_port}/orders"})
    load = json.loads(manifest.read_text())
    report = json.loads(result.read_text())
    if status.returncode != int(not report["passes"]):
        raise RuntimeError("Unexpected qualifier exit code")
    cohort = report["cohorts"][0]
    return {"run": directory.name, "poll_ms": poll, "max_inflight": limit, "passes": report["passes"],
            "server": server_latency(snapshots[0]["orders_buckets"], snapshots[-1]["orders_buckets"]),
            "accepted": cohort["accepted"], "completed": cohort["completed"],
            "p99_completion_ms": round(1000 * cohort["p99_completion_seconds"], 2)
            if cohort["p99_completion_seconds"] is not None else None,
            "client_p95_ms": load["p95_client_millis"], "late": load["dropped_late"],
            "inflight_full": load["dropped_inflight_full"], "mid_backlog": cohort["backlog_at_midpoint"],
            "end_backlog": cohort["backlog_at_end"], "peak_sampled_queue": max(r["queue"] for r in snapshots)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--vary", choices=["poll", "inflight"], default="poll")
    parser.add_argument("--values", type=int, nargs=2, default=[50, 10])
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--fixed-poll-ms", type=int, default=50, help="Worker interval for inflight sweeps")
    parser.add_argument("--rate", type=int, default=400)
    parser.add_argument("--seconds", type=int, default=30)
    parser.add_argument("--preconnect", action="store_true", help="Warm the measured HTTP clients using GET readiness")
    parser.add_argument("--warmup", type=int, default=5)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if min(*args.values, args.fixed_poll_ms, args.repeats, args.rate, args.seconds, args.warmup) <= 0 or len(set(args.values)) != 2:
        parser.error("Choose distinct settings and positive parameters")
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=False)
    rows = []
    with tempfile.TemporaryDirectory(prefix="perf-") as tmp:
        scratch = Path(tmp)
        data.build(scratch, needs_fault=False, needs_legacy=False)
        data.run("javac", "-d", str(scratch), "bench/OpenLoop.java")
        for repeat in range(args.repeats):
            for value in (args.values if repeat % 2 == 0 else reversed(args.values)):
                with tempfile.TemporaryDirectory(prefix="trial-") as trial_dir:
                    cell = data.Scenario(scratch)
                    cell.pg = Path(trial_dir) / "pg"
                    try:
                        row = trial(cell, out / f"{repeat + 1}-{value}", args, value)
                        rows.append(row)
                        print(json.dumps(row), flush=True)
                    finally:
                        cell.close()
    key = "poll_ms" if args.vary == "poll" else "max_inflight"
    medians = {}
    for value in args.values:
        group = [r for r in rows if r[key] == value]
        medians[value] = {k: statistics.median(r[k] for r in group)
                          for k in ("p99_completion_ms", "client_p95_ms", "late", "inflight_full")
                          if all(r[k] is not None for r in group)}
    summary = {"settings": {k: v for k, v in vars(args).items() if k != "output"},
               "trials": rows, "medians": medians}
    (out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    print(json.dumps(medians))


if __name__ == "__main__":
    main()
