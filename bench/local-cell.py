#!/usr/bin/env python3
"""Measure a disposable native PostgreSQL cell through the real orders endpoint."""
import argparse
import importlib.util
import os
import subprocess
from pathlib import Path
import tempfile
import time

root = Path(__file__).resolve().parents[1]
module = importlib.util.spec_from_file_location("data_local", root / "scripts/data-local.py")
data = importlib.util.module_from_spec(module)
module.loader.exec_module(data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--rate", type=int, default=100)
    parser.add_argument("--seconds", type=int, default=30)
    parser.add_argument("--output", type=Path, default=root / "evidence/local/cell")
    parser.add_argument("--worker-poll-ms", type=int, default=50)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="release-bench-") as tmp:
        scratch = Path(tmp)
        cell = data.Scenario(scratch)
        try:
            data.build(scratch, needs_fault=False, needs_legacy=False)
            cell.start_database()
            cell.start("orders", "orders", cell.order_port, "bench-orders")
            cell.start("worker", "fulfillment", cell.worker_port, "bench-worker",
                       WORKER_POLL_MS=str(args.worker_poll_ms))
            cell.submit("bench-warmup")
            cell.wait_effect("bench-warmup", "bench-worker", deadline_seconds=30)
            output = args.output.resolve()
            output.mkdir(parents=True, exist_ok=True)
            data.run(str(root / "bench/load.sh"), "--target", f"local=http://127.0.0.1:{cell.order_port}",
                     "--rate", str(args.rate), "--seconds", str(args.seconds), "--output", str(output / "load.json"))
            time.sleep(15)
            (output / "cells.json").write_text('{"local":"LOCAL_BENCH_DSN"}\n')
            return subprocess.run(["python3", str(root / "bench/qualify.py"), str(output / "load.json"),
                     "--cells", str(output / "cells.json"), "--output", str(output / "goodput.json"),
                     "--min-duration", str(args.seconds)], env={
                         **os.environ, "LOCAL_BENCH_DSN": f"postgresql://postgres@127.0.0.1:{cell.db_port}/orders"
                     }, check=False).returncode
        finally:
            cell.close()


if __name__ == "__main__":
    raise SystemExit(main())
